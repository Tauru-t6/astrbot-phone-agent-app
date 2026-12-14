package com.tauru.astrbotphoneagent.logic

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.decodeFromStream
import java.io.InputStream
import java.security.MessageDigest

// Keep the existing on-disk shape, including the nested JSON string. Decode it
// once while reading the file, instead of parsing every result on each write.
private object ResultString : KSerializer<ResultEnvelope> {
    override val descriptor = String.serializer().descriptor
    override fun deserialize(decoder: Decoder): ResultEnvelope = protocolJson.decodeFromString(decoder.decodeString())
    override fun serialize(encoder: Encoder, value: ResultEnvelope) = encoder.encodeString(protocolJson.encodeToString(value))
}

@Serializable
private data class Receipt(
    val identity: String,
    @Serializable(with = ResultString::class) val result: ResultEnvelope,
)

private val identityDigest = Regex("[0-9a-f]{64}")
private val snapshotActions = setOf("ui_snapshot", "ui_visual_snapshot")
private val transientReads = setOf("screenshot", "screen_text", "location")

private fun digest(text: String): String = MessageDigest.getInstance("SHA-256")
    .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

private fun ResultEnvelope.forStorage(): ResultEnvelope = when {
    action in snapshotActions && success -> copy(success = false, output = null,
        errorCode = "ui_snapshot_expired", error = "请重新读取界面")
    action in transientReads && success -> copy(success = false, output = null,
        errorCode = "result_not_cached", error = "本次读取结果未保留，请重新发起读取")
    action in transientReads || action in snapshotActions -> copy(output = null, error = when (errorCode) {
        "ui_snapshot_expired" -> "请重新读取界面"
        "result_not_cached" -> "本次读取结果未保留，请重新发起读取"
        else -> "读取未完成，请检查手机"
    })
    action == "input_text" -> copy(output = null, error = if (success) "" else "输入未确认，请检查手机")
    output != null && output.toByteArray().size > 8192 -> copy(output = null)
    else -> this
}

/** Access is serialized by CommandRunner. A failed commit never publishes a new generation. */
internal class CommandReceipts(private val commit: (ByteArray) -> Unit) {
    private var entries: Map<String, Receipt> = emptyMap()

    @OptIn(ExperimentalSerializationApi::class)
    fun restore(input: InputStream, now: Double) {
        val saved = protocolJson.decodeFromStream<Map<String, Receipt>>(input)
        val normalized = saved.mapValues { (id, entry) ->
            require(entry.identity.isNotEmpty() && entry.result.commandId == id)
            val identity = if (identityDigest.matches(entry.identity)) entry.identity else digest(entry.identity)
            Receipt(identity, entry.result.forStorage())
        }.filterValues { it.result.finishedAtEpochSec >= now - RETENTION_SECONDS }
        if (saved == normalized && normalized.size <= MAX_COUNT && encode(normalized).size <= MAX_BYTES) {
            entries = normalized
        } else {
            // Do not accept new work if migration would lose a live ID.
            require(persist(normalized, now)) { "Live receipt history exceeds capacity" }
        }
    }

    fun identity(command: CommandEnvelope): String = digest(protocolJson.encodeToString(command))

    fun lookup(id: String, identity: String, now: Double): ResultEnvelope? {
        val entry = entries[id] ?: return null
        if (entry.result.finishedAtEpochSec < now - RETENTION_SECONDS) return null
        if (entry.identity != identity) return entry.result.copy(success = false, output = null,
            errorCode = "id_conflict", error = "命令 ID 已被使用")
        return entry.result
    }

    fun record(identity: String, result: ResultEnvelope): Boolean {
        val now = result.finishedAtEpochSec
        val next = entries.filterValues { it.result.finishedAtEpochSec >= now - RETENTION_SECONDS }.toMutableMap()
        next[result.commandId] = Receipt(identity, result.forStorage())
        return persist(next, now)
    }

    private fun encode(values: Map<String, Receipt>) = protocolJson.encodeToString(values).toByteArray()

    private fun persist(values: Map<String, Receipt>, now: Double): Boolean {
        var retained = values
        var bytes = encode(retained)
        if (retained.size > MAX_COUNT || bytes.size > MAX_BYTES) {
            // An accepted command can be dated 300 s ahead and valid for 300 s.
            // Only discard older receipts under pressure. Never evict a live write.
            retained = retained.filterValues { it.result.finishedAtEpochSec >= now - REPLAY_WINDOW_SECONDS }
            if (retained.size > MAX_COUNT) return false
            bytes = encode(retained)
            if (bytes.size > MAX_BYTES) return false
        }
        commit(bytes)
        entries = retained
        return true
    }

    companion object {
        const val MAX_COUNT = 4096
        const val MAX_BYTES = 2 * 1024 * 1024
        private const val RETENTION_SECONDS = 86400
        private const val REPLAY_WINDOW_SECONDS = 600
    }
}
