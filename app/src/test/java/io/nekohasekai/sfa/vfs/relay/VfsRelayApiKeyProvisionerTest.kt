package io.nekohasekai.sfa.vfs.relay

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VfsRelayApiKeyProvisionerTest {
    private val server =
        VfsRelayServer(
            id = "server-1",
            name = "Mini",
            baseUrl = "https://relay.example/relay/v1",
            apiKeyCiphertext = "unused",
            createdAt = 1,
        )

    private val apiKey = "rak_" + "A".repeat(43)

    private fun responseClient(
        code: Int,
        body: String,
        seen: MutableList<Request> = mutableListOf(),
    ): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                seen += chain.request()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("test")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

    @Test
    fun meReadsIdentityAndSendsTheApiKey() {
        val seen = mutableListOf<Request>()
        val identity =
            VfsRelayApiKeyProvisioner(
                responseClient(
                    200,
                    """{"relayId":"rl_1234567890123456789012","deviceId":"dev_1","name":"Pixel","apiKeyId":"MDEyMzQ1Njc4OTo7PD0-Pw"}""",
                    seen,
                ),
            ).me(VfsRelayApiKeyProvisioner().targetOf(server, apiKey))

        assertEquals("rl_1234567890123456789012", identity.relayId)
        assertEquals("dev_1", identity.deviceId)
        assertEquals("Pixel", identity.name)
        assertEquals("MDEyMzQ1Njc4OTo7PD0-Pw", identity.apiKeyId)
        assertEquals("Bearer $apiKey", seen.single().header("Authorization"))
        assertEquals("https://relay.example/relay/v1/me", seen.single().url.toString())
    }

    @Test
    fun revokedDeviceIsReportedAsDeviceRevoked() {
        val provisioner =
            VfsRelayApiKeyProvisioner(
                responseClient(403, """{"code":"DEVICE_REVOKED","message":"revoked"}"""),
            )
        try {
            provisioner.me(provisioner.targetOf(server, apiKey))
            throw AssertionError("expected DEVICE_REVOKED")
        } catch (error: RelayProvisionException) {
            assertEquals("DEVICE_REVOKED", error.code)
        }
    }

    @Test
    fun fullBaseUrlKeepsPathAndRejectsOriginOnly() {
        assertEquals(
            "https://relay.example/relay/v1",
            VfsRelayApiKeyProvisioner.canonicalBaseUrl("https://relay.example/relay/v1"),
        )
        assertEquals(
            "https://relay.example/relay/v1",
            VfsRelayApiKeyProvisioner.canonicalBaseUrl("https://RELAY.example:443/relay/v1/"),
        )
        assertEquals(
            "https://relay.example:8443/relay/v1",
            VfsRelayApiKeyProvisioner.canonicalBaseUrl("https://relay.example:8443/relay/v1"),
        )
        assertNull(VfsRelayApiKeyProvisioner.canonicalBaseUrl("https://relay.example"))
        assertNull(VfsRelayApiKeyProvisioner.canonicalBaseUrl("https://relay.example/"))
        assertNull(VfsRelayApiKeyProvisioner.canonicalBaseUrl("http://relay.example/relay/v1"))
        assertNull(VfsRelayApiKeyProvisioner.canonicalBaseUrl("https://user:pass@relay.example/relay/v1"))
        assertNull(VfsRelayApiKeyProvisioner.canonicalBaseUrl("https://relay.example/relay/v1?token=x"))
        assertNull(VfsRelayApiKeyProvisioner.canonicalBaseUrl("not a url"))
    }

    @Test
    fun requestUrlsKeepTheRelayBasePath() {
        val base = "https://relay.example/relay/v1"
        assertEquals("$base/me", VfsRelayApiKeyProvisioner.meUrl(base))
        assertEquals("$base/links", VfsRelayApiKeyProvisioner.linksUrl(base))
        assertEquals("wss://relay.example/relay/v1/provider", relayProviderUrl(base))
        assertNull(relayProviderUrl("https://relay.example"))
        assertNull(relayProviderUrl("http://relay.example/relay/v1"))
    }

    @Test
    fun targetUsesRelayServerAndApiKey() {
        val provisioner = VfsRelayApiKeyProvisioner()
        val target = provisioner.targetOf(server, apiKey)
        assertEquals("https://relay.example/relay/v1", target.canonicalBase)
        assertEquals("server-1", target.serverId)
        assertEquals(apiKey, target.apiKey)

        for (bad in listOf("relay_legacy", "whsec_abc", "rak_", "rak_has space")) {
            try {
                provisioner.targetOf(server, bad)
                throw AssertionError("expected INVALID_API_KEY: $bad")
            } catch (error: RelayProvisionException) {
                assertEquals("INVALID_API_KEY", error.code)
            }
        }
        try {
            provisioner.targetOf(server.copy(baseUrl = "http://relay.example/relay/v1"), apiKey)
            throw AssertionError("expected INVALID_RELAY_URL")
        } catch (error: RelayProvisionException) {
            assertEquals("INVALID_RELAY_URL", error.code)
        }
    }
}
