package com.tauru.astrbotphoneagent.logic

import org.junit.Assert.*
import org.junit.Test

class CredentialOriginTest {
    private val origin = "https://astrbot.example.com:443"

    @Test fun tokenWithEmptyBoundOriginIsNeverReturned() {
        assertEquals("", authorizedCredential("pcd_token", "", "https://astrbot.example.com/api"))
        assertEquals("", authorizedCredential("pcd_token", "   ", "https://astrbot.example.com/api"))
    }

    @Test fun tokenBoundToADifferentOriginIsNeverReturned() {
        assertEquals("", authorizedCredential("pcd_token", origin, "https://evil.example.com/api"))
        // A different port or scheme is a different origin.
        assertEquals("", authorizedCredential("pcd_token", origin, "https://astrbot.example.com:8443/api"))
        assertEquals("", authorizedCredential("pcd_token", origin, "http://astrbot.example.com/api"))
    }

    @Test fun tokenBoundToTheMatchingOriginIsReturned() {
        assertEquals("pcd_token", authorizedCredential("pcd_token", origin, "https://astrbot.example.com/some/path"))
        // Path and host-case differences do not change the origin.
        assertEquals("pcd_token", authorizedCredential("pcd_token", origin, "https://ASTRBOT.example.com/"))
    }

    @Test fun missingTokenOrUnparseableTargetIsNeverReturned() {
        assertEquals("", authorizedCredential("", origin, "https://astrbot.example.com/api"))
        assertEquals("", authorizedCredential("pcd_token", origin, "not a url"))
    }

    @Test fun migrationBindsLegacyTokensToTheCurrentUrlWithoutOverwritingAnExistingBinding() {
        val bindings = legacyOriginBindings(
            pluginUrl = "https://astrbot.example.com", relayUrl = "https://relay.example.com:8443/",
            serverUrl = "https://astrbot.example.com",
            pluginJwt = "pcd_a", sharedToken = "shared", relayToken = "relay", openApiKey = "abk_key",
            pluginTokenOrigin = "", sharedTokenOrigin = "", relayTokenOrigin = "", openApiKeyOrigin = "",
        )
        assertEquals(mapOf(
            "plugin_token_origin" to "https://astrbot.example.com:443",
            "shared_token_origin" to "https://astrbot.example.com:443",
            "relay_token_origin" to "https://relay.example.com:8443",
            "openapi_key_origin" to "https://astrbot.example.com:443",
        ), bindings)
    }

    @Test fun migrationNeverRewritesAnExistingBindingAndSkipsEmptyTokens() {
        val bindings = legacyOriginBindings(
            pluginUrl = "https://astrbot.example.com", relayUrl = "https://relay.example.com",
            serverUrl = "https://astrbot.example.com",
            pluginJwt = "pcd_a", sharedToken = "shared", relayToken = "", openApiKey = "abk_key",
            pluginTokenOrigin = "https://old.example.com:443", sharedTokenOrigin = "", relayTokenOrigin = "",
            openApiKeyOrigin = "https://old.example.com:443",
        )
        // plugin_jwt and openapi_key keep their existing (old) bindings; relay has no token.
        assertEquals(mapOf("shared_token_origin" to "https://astrbot.example.com:443"), bindings)
    }

    @Test fun migrationBindsNothingForAnUnparseableUrl() {
        val bindings = legacyOriginBindings(
            pluginUrl = "not a url", relayUrl = "", serverUrl = "not a url",
            pluginJwt = "pcd_a", sharedToken = "shared", relayToken = "relay", openApiKey = "abk_key",
            pluginTokenOrigin = "", sharedTokenOrigin = "", relayTokenOrigin = "", openApiKeyOrigin = "",
        )
        assertTrue(bindings.isEmpty())
    }
}
