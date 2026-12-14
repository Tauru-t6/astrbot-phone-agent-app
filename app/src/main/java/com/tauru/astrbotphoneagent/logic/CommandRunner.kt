package com.tauru.astrbotphoneagent.logic

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import android.util.AtomicFile
import com.tauru.astrbotphoneagent.BuildConfig
import androidx.core.content.ContextCompat
import androidx.core.location.LocationCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.resume

/** Serializes phone mutations and deduplicates retries across transports/restarts. */
class CommandRunner(private val context: Context, private val executor: ShizukuCommandExecutor) {
    var onDangerousCommand: (suspend (CommandEnvelope) -> Boolean)? = null

    // Actions the user has explicitly opted out of the on-device prompt.
    var autoApproveActions: () -> Set<String> = { emptySet() }
    var onCommandStarted: ((CommandEnvelope) -> Unit)? = null
    var onCommandFinished: ((CommandEnvelope, ResultEnvelope) -> Unit)? = null
    private val gate = Mutex()
    private val journal = AtomicFile(File(context.filesDir, "command_receipts.json"))
    private var receipts: CommandReceipts? = null

    private fun loadReceipts(): CommandReceipts {
        receipts?.let { return it }
        val loaded = CommandReceipts(::writeJournal)
        val input = try {
            journal.openRead()
        } catch (error: FileNotFoundException) {
            if (journal.baseFile.exists()) throw error
            null
        }
        input?.use { loaded.restore(it, System.currentTimeMillis() / 1000.0) }
        receipts = loaded
        return loaded
    }

    suspend fun prepareReceipts() = withContext(Dispatchers.IO) {
        gate.withLock { receiptStore() != null }
    }

    private fun receiptStore(): CommandReceipts? = try {
        loadReceipts()
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    suspend fun run(envelope: CommandEnvelope): ResultEnvelope = withContext(Dispatchers.IO) {
        gate.withLock {
            if (targetDeviceMismatch(envelope, DeviceIdentity.deviceId(context), requireTargetDevice = BuildConfig.IS_BOT_DEVICE))
                return@withLock envelope.result(false, code = "device_mismatch", error = "命令目标不是当前手机")
            val invalid = commandValidationError(envelope, System.currentTimeMillis() / 1000.0,
                requireTargetDevice = BuildConfig.IS_BOT_DEVICE,
                isBotDevice = BuildConfig.IS_BOT_DEVICE)
            if (invalid != null) return@withLock envelope.result(false, code = "invalid_command", error = invalid)
            val store = receiptStore() ?: return@withLock envelope.result(false, code = "receipt_unavailable",
                error = "无法读取命令记录，请检查手机存储")
            val identity = store.identity(envelope)
            store.lookup(envelope.commandId, identity, System.currentTimeMillis() / 1000.0)?.let { return@withLock it }
            val interrupted = envelope.result(false, code = "interrupted", error = "上次执行被中断，结果未知，请检查后重新发起")
            // Commit the recovery marker before allowing any phone operation.
            if (!record(store, identity, interrupted)) return@withLock envelope.result(false,
                code = "receipt_unavailable", error = "无法保存命令记录，请检查存储空间或稍后重试")
            runCatching { onCommandStarted?.invoke(envelope) }
            val remaining = ((envelope.createdAtEpochSec + envelope.deadline) * 1000 - System.currentTimeMillis()).toLong().coerceAtLeast(1)
            val result = try {
                withTimeoutOrNull(remaining) {
                    val needsConfirmation = needsDeviceConfirmation(envelope, autoApproveActions())
                    if (needsConfirmation && onDangerousCommand?.invoke(envelope) != true) {
                        envelope.result(false, code = "denied", error = "操作未在手机上获得确认")
                    } else execute(envelope)
                } ?: envelope.result(false, code = "timeout", error = "命令等待或执行超时")
            } catch (cancelled: CancellationException) {
                val cancelledResult = envelope.result(false, code = "cancelled", error = "任务已取消")
                record(store, identity, cancelledResult)
                runCatching { onCommandFinished?.invoke(envelope, cancelledResult) }
                throw cancelled
            } catch (_: Exception) {
                envelope.result(false, code = "internal", error = "手机执行失败，请检查权限和设备状态")
            }
            // If the final write fails, the durable interrupted marker still prevents replay.
            record(store, identity, result)
            runCatching { onCommandFinished?.invoke(envelope, result) }
            result
        }
    }

    private fun record(store: CommandReceipts, identity: String, result: ResultEnvelope): Boolean = try {
        store.record(identity, result)
    } catch (_: IOException) {
        false
    }

    private fun writeJournal(bytes: ByteArray) {
        val stream = journal.startWrite()
        try {
            stream.write(bytes)
            journal.finishWrite(stream)
        } catch (error: Exception) {
            journal.failWrite(stream)
            throw error
        }
    }

    private suspend fun execute(envelope: CommandEnvelope): ResultEnvelope = when (envelope.action) {
        "location" -> runLocation(envelope)
        "send_notification" -> {
            val posted = Notifier.post(context, envelope.args["title"].orEmpty().ifBlank { "提醒" },
                envelope.args["text"].orEmpty(), envelope.args["notification_id"] ?: envelope.commandId)
            envelope.result(posted, if (posted) """{"posted":true}""" else null,
                if (posted) "" else "denied", if (posted) "" else "通知权限或通知渠道未开启")
        }
        else -> {
            val outcome = runInterruptible(Dispatchers.IO) { executor.execute(envelope.action, envelope.args) }
            when (outcome) {
                is ShizukuCommandExecutor.CommandOutcome.Ok -> envelope.result(true, outcome.output)
                is ShizukuCommandExecutor.CommandOutcome.Fail -> envelope.result(false, code = outcome.errorCode, error = outcome.message)
            }
        }
    }

    private suspend fun runLocation(envelope: CommandEnvelope): ResultEnvelope {
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!coarse && !fine) return envelope.result(false, code = "denied", error = "请在系统设置中授予定位权限")
        val highAccuracy = envelope.args["high_accuracy"].toBoolean()
        if (highAccuracy && !fine) return envelope.result(false, code = "denied", error = "精确定位需要精确位置权限")
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val provider = when {
            highAccuracy && manager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            fine && manager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            else -> return envelope.result(false, code = "unavailable", error = "系统定位未开启")
        }
        val timeoutSeconds = envelope.args["timeout_seconds"]?.toLongOrNull()?.coerceIn(3L, 30L) ?: 20L
        val location = withTimeoutOrNull(timeoutSeconds * 1000) {
            suspendCancellableCoroutine<Location?> { continuation ->
                val signal = androidx.core.os.CancellationSignal()
                continuation.invokeOnCancellation { signal.cancel() }
                try {
                    LocationManagerCompat.getCurrentLocation(manager, provider, signal,
                        ContextCompat.getMainExecutor(context)) { fix -> if (continuation.isActive) continuation.resume(fix) }
                } catch (_: SecurityException) { if (continuation.isActive) continuation.resume(null) }
            }
        } ?: return envelope.result(false, code = "timeout", error = "${timeoutSeconds} 秒内未获取到位置")
        val output = JSONObject(PhoneLocationPayload.encode(
            latitude = location.latitude,
            longitude = location.longitude,
            fixTimeMs = location.time,
            fixElapsedRealtimeNanos = location.elapsedRealtimeNanos,
            nowElapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos(),
            provider = provider,
            accuracyMeters = if (location.hasAccuracy()) location.accuracy.toDouble() else null,
            isMock = LocationCompat.isMock(location),
            addressRequested = envelope.args["include_address"].toBoolean(),
        )).toString()
        return envelope.result(true, output)
    }

    private fun CommandEnvelope.result(success: Boolean, output: String? = null, code: String = "", error: String = "") =
        ResultEnvelope(commandId = commandId, success = success, action = action, output = output,
            error = error.take(500), errorCode = code, finishedAtEpochSec = System.currentTimeMillis() / 1000.0)

    companion object {
        fun newCommandId(): String = "c-" + UUID.randomUUID().toString().replace("-", "").take(12)
    }
}
