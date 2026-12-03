package com.tauru.astrbotphoneagent.logic

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.tauru.astrbotphoneagent.data.ConnectionSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun canonicalOrigin(rawUrl: String): String {
    val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return ""
    return "${parsed.scheme.lowercase()}://${parsed.host.lowercase()}:${parsed.port}"
}

/**
 * The stored credential for a request to [targetUrl], or "" when it must not
 * be sent. Fails closed: no credential leaves this phone unless it is bound
 * to exactly the request's origin, so an unbound legacy token is refused.
 */
internal fun authorizedCredential(token: String, boundOrigin: String, targetUrl: String): String {
    if (token.isBlank()) return ""
    val actual = canonicalOrigin(targetUrl)
    if (boundOrigin.isBlank() || actual.isBlank() || boundOrigin != actual) return ""
    return token
}

/**
 * Origin bindings a 0.5.x install is missing: each stored token whose origin is
 * still empty is bound to the origin of the URL it is sent to. An existing
 * binding is never rewritten, and an unparseable URL binds nothing.
 */
internal fun legacyOriginBindings(
    pluginUrl: String, relayUrl: String, serverUrl: String,
    pluginJwt: String, sharedToken: String, relayToken: String, openApiKey: String,
    pluginTokenOrigin: String, sharedTokenOrigin: String, relayTokenOrigin: String, openApiKeyOrigin: String,
): Map<String, String> {
    fun binding(token: String, bound: String, targetUrl: String): String? {
        if (token.isBlank() || bound.isNotBlank()) return null
        return canonicalOrigin(targetUrl).takeIf { it.isNotEmpty() }
    }
    val plugin = binding(pluginJwt, pluginTokenOrigin, pluginUrl)
    val shared = binding(sharedToken, sharedTokenOrigin, pluginUrl)
    val relay = binding(relayToken, relayTokenOrigin, relayUrl)
    val openApi = binding(openApiKey, openApiKeyOrigin, serverUrl)
    return buildMap {
        if (plugin != null) put("plugin_token_origin", plugin)
        if (shared != null) put("shared_token_origin", shared)
        if (relay != null) put("relay_token_origin", relay)
        if (openApi != null) put("openapi_key_origin", openApi)
    }
}

private val Context.logicDataStore by preferencesDataStore(name = "logic_config")

/**
 * Private app configuration. Public builds start without server addresses,
 * identities, or credentials; the settings page provisions them after install.
 */
class LogicConfig(private val context: Context) {

    private object Keys {
        val astrbotBaseUrl = stringPreferencesKey("astrbot_base_url")
        val openApiKey = stringPreferencesKey("openapi_key")
        val chatUsername = stringPreferencesKey("chat_username")
        val chatSession = stringPreferencesKey("chat_session")
        val pluginBaseUrl = stringPreferencesKey("plugin_base_url")
        val pluginJwt = stringPreferencesKey("plugin_jwt")
        val sharedToken = stringPreferencesKey("shared_token")
        val relayBaseUrl = stringPreferencesKey("relay_base_url")
        val relayToken = stringPreferencesKey("relay_token")
        val pluginTokenOrigin = stringPreferencesKey("plugin_token_origin")
        val sharedTokenOrigin = stringPreferencesKey("shared_token_origin")
        val relayTokenOrigin = stringPreferencesKey("relay_token_origin")
        val openApiKeyOrigin = stringPreferencesKey("openapi_key_origin")
        val deviceName = stringPreferencesKey("device_name")
        val autoApproveActions = stringPreferencesKey("auto_approve_actions")
        val notificationForwarding = booleanPreferencesKey("notification_forwarding")
        val healthConnectEnabled = booleanPreferencesKey("health_connect_enabled")
        val healthClearPending = booleanPreferencesKey("health_clear_pending")
        val healthLastUpload = stringPreferencesKey("health_last_upload")
        val healthLastAttempt = stringPreferencesKey("health_last_attempt")
        val healthLastAttemptStatus = stringPreferencesKey("health_last_attempt_status")
        val healthLastRecordDate = stringPreferencesKey("health_last_record_date")
        val healthOriginPackage = stringPreferencesKey("health_origin_package")
    }

    companion object {
        const val DEFAULT_ASTRBOT_URL = ""
        // Plugin routes live behind the dashboard's /api/plug/ proxy and
        // authenticate with a dashboard JWT (the OpenAPI abk_ key is not
        // accepted on that router). registerDevice sends this Bearer token.
        const val DEFAULT_PLUGIN_URL = ""
        // Configure the relay endpoint in the app settings when needed.
        const val DEFAULT_RELAY_URL = ""
        const val DEFAULT_RELAY_TOKEN = ""
        const val DEFAULT_SHARED_TOKEN = ""
        val DEFAULT_USERNAME = ""
        const val DEFAULT_SESSION = "phone_app"
        // App version comes from BuildConfig.VERSION_NAME; the stale hardcoded
        // constant was removed to avoid drift between Gradle and the config.
        // The dashboard token is intentionally provisioned after installation.
        const val DEFAULT_DASHBOARD_JWT = ""
        // The OpenAPI key is intentionally provisioned after installation.
        const val DEFAULT_OPENAPI_KEY = ""
        // Sensitive actions still prompt on the phone unless the user lists them
        // here. A screenshot is user-requested and delivered to the user's own
        // conversation, so it is pre-approved; screen_text is not.
        val DEFAULT_AUTO_APPROVE: String
            get() = if (com.tauru.astrbotphoneagent.BuildConfig.IS_BOT_DEVICE) "screenshot" else ""
    }

    val astrbotBaseUrl: Flow<String> = context.logicDataStore.data.map { it[Keys.astrbotBaseUrl] ?: DEFAULT_ASTRBOT_URL }
    val openApiKey: Flow<String> = context.logicDataStore.data.map { it[Keys.openApiKey] ?: DEFAULT_OPENAPI_KEY }
    val chatUsername: Flow<String> = context.logicDataStore.data.map { it[Keys.chatUsername] ?: DEFAULT_USERNAME }
    val chatSession: Flow<String> = context.logicDataStore.data.map { it[Keys.chatSession] ?: DEFAULT_SESSION }
    val pluginBaseUrl: Flow<String> = context.logicDataStore.data.map { it[Keys.pluginBaseUrl] ?: DEFAULT_PLUGIN_URL }
    val pluginJwt: Flow<String> = context.logicDataStore.data.map { it[Keys.pluginJwt] ?: DEFAULT_DASHBOARD_JWT }
    val sharedTokenFlow: Flow<String> = context.logicDataStore.data.map { it[Keys.sharedToken] ?: DEFAULT_SHARED_TOKEN }
    val relayBaseUrl: Flow<String> = context.logicDataStore.data.map { it[Keys.relayBaseUrl] ?: DEFAULT_RELAY_URL }
    val relayToken: Flow<String> = context.logicDataStore.data.map { it[Keys.relayToken] ?: DEFAULT_RELAY_TOKEN }
    val deviceName: Flow<String> = context.logicDataStore.data.map { it[Keys.deviceName] ?: "phone" }
    val autoApproveActionsFlow: Flow<String> =
        context.logicDataStore.data.map { it[Keys.autoApproveActions] ?: DEFAULT_AUTO_APPROVE }
    val notificationForwardingFlow: Flow<Boolean> =
        context.logicDataStore.data.map { it[Keys.notificationForwarding] ?: false }

    val connectionSettings: Flow<ConnectionSettings> = context.logicDataStore.data.map { prefs ->
        ConnectionSettings(
            serverUrl = prefs[Keys.astrbotBaseUrl] ?: DEFAULT_ASTRBOT_URL,
            pluginUrl = prefs[Keys.pluginBaseUrl] ?: DEFAULT_PLUGIN_URL,
            relayUrl = prefs[Keys.relayBaseUrl] ?: DEFAULT_RELAY_URL,
            chatUsername = prefs[Keys.chatUsername] ?: DEFAULT_USERNAME,
            apiKeyConfigured = (prefs[Keys.openApiKey] ?: DEFAULT_OPENAPI_KEY).isNotBlank(),
            pluginTokenConfigured = (prefs[Keys.pluginJwt] ?: DEFAULT_DASHBOARD_JWT).isNotBlank(),
            sharedTokenConfigured = (prefs[Keys.sharedToken] ?: DEFAULT_SHARED_TOKEN).isNotBlank(),
            relayTokenConfigured = (prefs[Keys.relayToken] ?: DEFAULT_RELAY_TOKEN).isNotBlank(),
        )
    }

    val appVersion: String get() = com.tauru.astrbotphoneagent.BuildConfig.VERSION_NAME

    suspend fun sharedToken(): String = sharedTokenFlow.first()
    suspend fun astrbotUrl(): String = astrbotBaseUrl.first().trimEnd('/')
    suspend fun apiKey(): String = openApiKey.first()
    suspend fun username(): String = chatUsername.first()
    suspend fun session(): String = DEFAULT_SESSION
    suspend fun pluginUrl(): String = pluginBaseUrl.first().trimEnd('/')
    suspend fun pluginJwt(): String = pluginJwt.first()
    suspend fun relayUrl(): String = relayBaseUrl.first().trimEnd('/')
    suspend fun relayTokenValue(): String = relayToken.first()

    /**
     * One DataStore snapshot of every credential-bearing URL/token/origin, so
     * a request never mixes values from two different settings revisions.
     */
    data class Credentials(
        val pluginUrl: String,
        val pluginJwt: String,
        val pluginTokenOrigin: String,
        val sharedToken: String,
        val sharedTokenOrigin: String,
        val relayUrl: String,
        val relayToken: String,
        val relayTokenOrigin: String,
        val serverUrl: String,
        val openApiKey: String,
        val openApiKeyOrigin: String,
        val chatUsername: String,
    )

    suspend fun credentials(): Credentials {
        val prefs = context.logicDataStore.data.first()
        fun url(key: Preferences.Key<String>) = prefs[key].orEmpty().trimEnd('/')
        fun value(key: Preferences.Key<String>) = prefs[key].orEmpty()
        return Credentials(
            pluginUrl = url(Keys.pluginBaseUrl),
            pluginJwt = value(Keys.pluginJwt),
            pluginTokenOrigin = value(Keys.pluginTokenOrigin),
            sharedToken = value(Keys.sharedToken),
            sharedTokenOrigin = value(Keys.sharedTokenOrigin),
            relayUrl = url(Keys.relayBaseUrl),
            relayToken = value(Keys.relayToken),
            relayTokenOrigin = value(Keys.relayTokenOrigin),
            serverUrl = url(Keys.astrbotBaseUrl),
            openApiKey = value(Keys.openApiKey),
            openApiKeyOrigin = value(Keys.openApiKeyOrigin),
            chatUsername = value(Keys.chatUsername),
        )
    }

    /**
     * One-time upgrade for installs from before credentials were origin-bound:
     * a stored token with no bound origin is bound to the origin it is sent to
     * today. An existing binding is never changed. Returns the rebound keys.
     */
    suspend fun migrateCredentialOrigins(): Set<String> {
        var migrated = emptySet<String>()
        context.logicDataStore.edit { prefs ->
            val updates = legacyOriginBindings(
                pluginUrl = prefs[Keys.pluginBaseUrl].orEmpty(),
                relayUrl = prefs[Keys.relayBaseUrl].orEmpty(),
                serverUrl = prefs[Keys.astrbotBaseUrl].orEmpty(),
                pluginJwt = prefs[Keys.pluginJwt].orEmpty(),
                sharedToken = prefs[Keys.sharedToken].orEmpty(),
                relayToken = prefs[Keys.relayToken].orEmpty(),
                openApiKey = prefs[Keys.openApiKey].orEmpty(),
                pluginTokenOrigin = prefs[Keys.pluginTokenOrigin].orEmpty(),
                sharedTokenOrigin = prefs[Keys.sharedTokenOrigin].orEmpty(),
                relayTokenOrigin = prefs[Keys.relayTokenOrigin].orEmpty(),
                openApiKeyOrigin = prefs[Keys.openApiKeyOrigin].orEmpty(),
            )
            for ((name, value) in updates) {
                val key = when (name) {
                    "plugin_token_origin" -> Keys.pluginTokenOrigin
                    "shared_token_origin" -> Keys.sharedTokenOrigin
                    "relay_token_origin" -> Keys.relayTokenOrigin
                    else -> Keys.openApiKeyOrigin
                }
                prefs[key] = value
            }
            migrated = updates.keys
        }
        return migrated
    }

    suspend fun autoApproveActions(): Set<String> =
        autoApproveActionsFlow.first().split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    suspend fun notificationForwarding(): Boolean = notificationForwardingFlow.first()
    suspend fun healthConnectEnabled(): Boolean = context.logicDataStore.data.first()[Keys.healthConnectEnabled] ?: false
    suspend fun healthClearPending(): Boolean = context.logicDataStore.data.first()[Keys.healthClearPending] ?: false
    suspend fun healthLastUpload(): Long = context.logicDataStore.data.first()[Keys.healthLastUpload]?.toLongOrNull() ?: 0L
    internal suspend fun healthSettings(): HealthSyncSettings {
        val prefs = context.logicDataStore.data.first()
        return HealthSyncSettings(
            enabled = prefs[Keys.healthConnectEnabled] ?: false,
            clearPending = prefs[Keys.healthClearPending] ?: false,
            lastUpload = prefs[Keys.healthLastUpload]?.toLongOrNull() ?: 0L,
            lastAttempt = prefs[Keys.healthLastAttempt]?.toLongOrNull() ?: 0L,
            lastAttemptStatus = prefs[Keys.healthLastAttemptStatus].orEmpty(),
            lastRecordDate = prefs[Keys.healthLastRecordDate].orEmpty(),
            originPackage = prefs[Keys.healthOriginPackage] ?: HealthSource.DEFAULT_PACKAGE,
        )
    }

    suspend fun update(updates: Map<String, String>) {
        context.logicDataStore.edit { prefs ->
            for ((key, value) in updates) {
                if (key == "health_connect_enabled" || key == "health_clear_pending") {
                    prefs[if (key == "health_connect_enabled") Keys.healthConnectEnabled else Keys.healthClearPending] = value == "true"
                    continue
                }
                if (key == "notification_forwarding") {
                    prefs[Keys.notificationForwarding] = value.trim().lowercase() in setOf("1", "true", "on", "yes")
                    continue
                }
                val prefKey = when (key) {
                    "astrbot_base_url" -> Keys.astrbotBaseUrl
                    "openapi_key" -> Keys.openApiKey
                    "chat_username" -> Keys.chatUsername
                    "chat_session" -> Keys.chatSession
                    "plugin_base_url" -> Keys.pluginBaseUrl
                    "plugin_jwt" -> Keys.pluginJwt
                    "shared_token" -> Keys.sharedToken
                    "relay_base_url" -> Keys.relayBaseUrl
                    "relay_token" -> Keys.relayToken
                    "plugin_token_origin" -> Keys.pluginTokenOrigin
                    "shared_token_origin" -> Keys.sharedTokenOrigin
                    "relay_token_origin" -> Keys.relayTokenOrigin
                    "openapi_key_origin" -> Keys.openApiKeyOrigin
                    "device_name" -> Keys.deviceName
                    "auto_approve_actions" -> Keys.autoApproveActions
                    "health_last_upload" -> Keys.healthLastUpload
                    "health_last_attempt" -> Keys.healthLastAttempt
                    "health_last_attempt_status" -> Keys.healthLastAttemptStatus
                    "health_last_record_date" -> Keys.healthLastRecordDate
                    "health_origin_package" -> Keys.healthOriginPackage
                    else -> null
                }
                if (prefKey != null) prefs[prefKey] = value
            }
        }
    }
}
