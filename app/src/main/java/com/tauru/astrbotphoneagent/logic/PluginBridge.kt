package com.tauru.astrbotphoneagent.logic

import android.content.Context
import com.tauru.astrbotphoneagent.BuildConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Keeps transport reachability separate from phone permission and registration. */
class PluginBridge(
    private val context: Context,
    private val config: LogicConfig,
    private val runner: CommandRunner,
    private val scope: CoroutineScope,
    private val executor: ShizukuCommandExecutor,
) {
    private val client = AstrBotClient(config)
    private val server = CommandServer(config, runner, scope)
    private val jobs = mutableListOf<Job>()
    private val syncMutex = Mutex()
    private val registrationMutex = Mutex()
    @Volatile private var relayUpdateRequired = false
    private val _serverState = MutableStateFlow<JSONObject?>(null)
    val serverState: StateFlow<JSONObject?> = _serverState.asStateFlow()
    private val _lastStatus = MutableStateFlow<DeviceStatusSnapshot?>(null)
    val lastStatus: StateFlow<DeviceStatusSnapshot?> = _lastStatus.asStateFlow()
    private val _bridgeState = MutableStateFlow(BridgeState())
    val bridgeState: StateFlow<BridgeState> = _bridgeState.asStateFlow()

    data class BridgeState(
        val serverPort: Int = -1,
        val directError: String? = null,
        val directVerified: Boolean? = null,
        val directUrls: List<String> = emptyList(),
        val checkedAtEpochMs: Long = 0,
        val registered: Boolean = false,
        val pluginConnected: Boolean = false,
        val lastSyncAtEpochMs: Long = 0,
        val relayReachable: Boolean = false,
        val lastError: String? = null,
        // Distinguishes "Shizuku service down" from "permission not granted";
        // the two need different user actions.
        val shizukuDetail: String = "",
        // Usage-access is a separate grant; without it screen time reads 0.
        val usageAccess: Boolean = false,
    ) {
        fun currentProbe(now: Long, port: Int = serverPort, urls: List<String> = directUrls): Boolean? {
            if (port <= 0 || serverPort != port || directUrls != urls || !registered || !pluginConnected) return null
            return directVerified.takeIf { now - checkedAtEpochMs in 0L until 300_000L }
        }
    }

    @Synchronized fun start() {
        if (jobs.any { it.isActive }) return
        jobs += scope.launch(Dispatchers.IO) { registerLoop() }
        jobs += scope.launch(Dispatchers.IO) { relayLoop() }
        jobs += scope.launch(Dispatchers.IO) {
            while (currentCoroutineContext().isActive) {
                refreshLocalStatus()
                delay(30_000)
            }
        }
        jobs += scope.launch(Dispatchers.IO) {
            while (currentCoroutineContext().isActive) {
                refreshServerState()
                delay(15_000)
            }
        }
        jobs += scope.launch(Dispatchers.IO) {
            // Periodic heartbeat: push the local status snapshot to the plugin so
            // the night guard has a fresh foreground source without polling.
            delay(10_000) // let the first refreshLocalStatus complete
            while (currentCoroutineContext().isActive) {
                postStatusHeartbeat()
                delay(45_000)
            }
        }
    }

    @Synchronized fun stop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
        server.stop()
        _bridgeState.value = BridgeState()
    }

    suspend fun refreshNow(): Boolean {
        refreshLocalStatus()
        return refreshServerState()
    }

    suspend fun checkConnection(): Boolean {
        _bridgeState.update { it.copy(directVerified = null) }
        registerOnce()
        refreshLocalStatus()
        postStatusHeartbeat()
        val connected = refreshServerState()
        val current = _bridgeState.value
        val verified = if (connected && current.registered && current.serverPort > 0) {
            try {
                client.checkDirectConnection()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (handleRevocation(error)) return false
                false
            }
        } else null
        _bridgeState.update {
            val sameRoute = it.serverPort == current.serverPort && it.directUrls == current.directUrls
            it.copy(checkedAtEpochMs = System.currentTimeMillis(),
                directVerified = if (sameRoute && it.registered && it.pluginConnected) verified else null)
        }
        return connected
    }

    private suspend fun handleRevocation(error: Exception): Boolean {
        if ((error as? AstrBotClient.ApiException)?.code != "device_revoked" || !config.pluginJwt().startsWith("pcd_")) return false
        withContext(NonCancellable) {
            // Pairing clears the OpenAPI key with the rest of the set, so revocation does too.
            config.update(mapOf("plugin_jwt" to "", "shared_token" to "", "relay_token" to "", "relay_base_url" to "",
                "plugin_token_origin" to "", "shared_token_origin" to "", "relay_token_origin" to "",
                "openapi_key" to "", "openapi_key_origin" to ""))
            synchronized(this@PluginBridge) {
                server.stop()
                jobs.forEach { it.cancel() }
                jobs.clear()
            }
            _serverState.value = null
            _bridgeState.update { it.copy(pluginConnected=false,registered=false,relayReachable=false,
                    serverPort=-1,directVerified=null,directError=null,lastError="此设备凭据已撤销，已停止接收命令，请重新配对") }
        }
        return true
    }

    suspend fun refreshServerState(): Boolean = syncMutex.withLock {
        try {
            if (config.pluginUrl().isBlank() || config.pluginJwt().isBlank()) {
                _bridgeState.update { it.copy(pluginConnected = false, directVerified = null, lastError = "请先在设置中配置插件地址和令牌") }
                return@withLock false
            }
            val body = client.fetchAppState()
            _serverState.value = body
            val now = System.currentTimeMillis()
            _bridgeState.update { it.copy(pluginConnected = true, lastSyncAtEpochMs = now, directVerified = it.currentProbe(now),
                lastError = if (relayUpdateRequired) RELAY_UPDATE_REQUIRED else null) }
            true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            if (handleRevocation(error)) return@withLock false
            _bridgeState.update { it.copy(pluginConnected = false, directVerified = null, lastError = safeError(error)) }
            false
        }
    }

    private suspend fun registerLoop() {
        while (currentCoroutineContext().isActive) {
            registerOnce()
            delay(60_000)
        }
    }

    private suspend fun registerOnce() = registrationMutex.withLock {
        try {
            val credentials = config.credentials()
            val token = credentials.sharedToken
            val relayConfigured = authorizedCredential(credentials.relayToken, credentials.relayTokenOrigin,
                credentials.relayUrl).isNotBlank()
            val port = withContext(Dispatchers.IO) {
                val job = currentCoroutineContext().job
                synchronized(this@PluginBridge) {
                    job.ensureActive()
                    if (token.isBlank()) {
                        server.stop()
                        -1
                    } else server.start()
                }
            }
            val urls = if (port > 0) CommandServer.directAddresses().map { "http://$it:$port" } else emptyList()
            val directError = when {
                token.isBlank() -> "未配置直连令牌"
                port < 0 -> "命令端口 ${CommandServer.commandPort(BuildConfig.IS_BOT_DEVICE)} 绑定失败"
                urls.isEmpty() -> "未找到可上报的局域网或 Tailscale 地址"
                else -> null
            }
            _bridgeState.update { it.copy(serverPort = port, directUrls = urls, directError = directError,
                directVerified = it.currentProbe(System.currentTimeMillis(), port, urls)) }
            if ((port < 0 && !relayConfigured) || credentials.pluginUrl.isBlank() || credentials.pluginJwt.isBlank()) {
                _bridgeState.update { it.copy(registered = false, directVerified = null) }
                return@withLock
            }
            val fingerprint = if (token.isBlank()) "" else CommandServer.tokenFingerprint(token)
            val registered = client.registerDevice(DeviceIdentity.deviceId(context), urls.firstOrNull().orEmpty(),
                fingerprint, urls, credentials)
            _bridgeState.update { it.copy(registered = registered, directVerified = if (registered) it.directVerified else null) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            if (!handleRevocation(error)) _bridgeState.update { it.copy(registered = false, directVerified = null, lastError = safeError(error)) }
        }
    }

    private suspend fun relayLoop() {
        while (currentCoroutineContext().isActive) {
            try {
                val credentials = config.credentials()
                if (authorizedCredential(credentials.relayToken, credentials.relayTokenOrigin, credentials.relayUrl).isNotBlank()) {
                    val command = client.relayPoll(DeviceIdentity.deviceId(context))
                    relayUpdateRequired = false
                    _bridgeState.update { it.copy(relayReachable = true,
                        lastError = it.lastError.takeUnless { error -> error == RELAY_UPDATE_REQUIRED }) }
                    if (command != null) coroutineScope {
                        val renewal = launch {
                            while (currentCoroutineContext().isActive) {
                                delay(15_000)
                                val taskId = client.relayTaskId(command.commandId) ?: break
                                try { client.relayRenew(taskId) }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { /* A later poll can recover the lease. */ }
                            }
                        }
                        try {
                            val result = runner.run(command)
                            client.relayReportResult(result)
                        } finally { renewal.cancel() }
                    }
                } else {
                    relayUpdateRequired = false
                    _bridgeState.update { it.copy(relayReachable = false,
                        lastError = it.lastError.takeUnless { error -> error == RELAY_UPDATE_REQUIRED }) }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: RelayUpdateRequiredException) {
                relayUpdateRequired = true
                _bridgeState.update { it.copy(relayReachable = false, lastError = RELAY_UPDATE_REQUIRED) }
            }
            catch (_: Exception) { _bridgeState.update { it.copy(relayReachable = false) } }
            delay(5_000)
        }
    }

    private suspend fun refreshLocalStatus() = withContext(Dispatchers.IO) {
        // Read the permission state before the shell call: a failing command
        // must not leave the UI stuck on a stale "Shizuku 未就绪".
        val ready = executor.shizukuReady()
        _bridgeState.update {
            it.copy(
                shizukuDetail = executor.shizukuDiagnostic(),
                usageAccess = executor.hasUsageAccess(),
            )
        }
        val json = try {
            val outcome = runInterruptible { executor.execute("status", emptyMap()) }
            val output = (outcome as? ShizukuCommandExecutor.CommandOutcome.Ok)?.output
            JSONObject(output ?: "{}")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A local capture failure still yields an honest, dated snapshot:
            // unknown fields stay null instead of freezing the old values.
            JSONObject()
        }
        val screenInteractive = when {
            !json.has("screen_interactive") || json.isNull("screen_interactive") -> null
            else -> json.optBoolean("screen_interactive")
        }
        _lastStatus.value = DeviceStatusSnapshot(
            batteryPercent = if (!json.has("battery_percent") || json.isNull("battery_percent")) null else json.optInt("battery_percent"),
            charging = json.optBoolean("charging"),
            foregroundPackage = json.optString("foreground_package").takeIf { it.isNotBlank() && it != "null" },
            screenOnSecondsToday = json.optLong("screen_on_seconds_today"),
            screenInteractive = screenInteractive,
            shizukuReady = ready, appVersion = config.appVersion,
            foregroundDebug = json.optString("foreground_debug").takeIf { it.isNotBlank() },
            reportedAtEpochSec = System.currentTimeMillis() / 1000.0,
        )
    }

    private suspend fun postStatusHeartbeat() {
        val snapshot = _lastStatus.value ?: return
        if (!_bridgeState.value.registered) return
        if (config.pluginUrl().isBlank() || config.pluginJwt().isBlank()) return
        try {
            if (!client.postDeviceStatus(snapshot).optBoolean("success")) {
                _bridgeState.update { it.copy(lastError = "服务器未确认设备心跳") }
                return
            }
            _bridgeState.update { it.copy(pluginConnected = true) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (handleRevocation(error)) return
            // A05: record a real error so the UI and diagnostics can show
            // heartbeat failure, not a silent no-op.
            _bridgeState.update { it.copy(lastError = "心跳上传失败：${safeError(error)}") }
        }
    }

    private fun safeError(error: Exception): String = if (error is AstrBotClient.ApiException)
        error.message ?: "连接失败" else "连接失败，请检查服务器地址和配置"
}
