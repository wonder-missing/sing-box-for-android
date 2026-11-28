package io.nekohasekai.sfa.vfs.relay

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

data class RelayServerTarget(
    val serverId: String,
    val name: String,
    val canonicalBase: String,
    val apiKey: String,
)

data class RelayDeviceIdentity(
    val relayId: String,
    val deviceId: String,
    val name: String,
    val apiKeyId: String,
)

class RelayProvisionException(
    val code: String,
    message: String,
    val retryable: Boolean = false,
) : Exception(message)

/**
 * Talks to one Relay Server with that device's Relay API Key.
 *
 * The Relay only authenticates transport. The device identity comes from
 * `GET /me`; Relay only authenticates the Relay API Key.
 */
class VfsRelayApiKeyProvisioner(
    private val client: OkHttpClient = defaultClient(),
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    fun targetOf(
        server: VfsRelayServer,
        apiKey: String,
    ): RelayServerTarget {
        val canonical = RelayServerValidation.canonicalHttpsBaseUrl(server.baseUrl)
            ?: throw RelayProvisionException(
                "INVALID_RELAY_URL",
                "The Relay URL must be a full HTTPS base such as https://host/relay/v1.",
                false,
            )
        val key = RelayServerValidation.normalizeApiKey(apiKey)
            ?: throw RelayProvisionException(
                "INVALID_API_KEY",
                "The Relay API Key is missing or invalid. Edit the Relay Server.",
                false,
            )
        return RelayServerTarget(
            serverId = server.id,
            name = server.name,
            canonicalBase = canonical,
            apiKey = key,
        )
    }

    fun me(target: RelayServerTarget): RelayDeviceIdentity {
        val request =
            Request.Builder()
                .url(meUrl(target.canonicalBase))
                .header("Authorization", "Bearer ${target.apiKey}")
                .header("Accept", "application/json")
                .get()
                .build()
        val (status, text) = execute(request)
        if (status !in 200..299) throw provisionError(status, text)
        val obj =
            parseObject(text)
                ?: throw RelayProvisionException("PROTOCOL_ERROR", "Relay Server returned an invalid device response.", false)
        val relayId = string(obj, "relayId")
        val deviceId = string(obj, "deviceId")
        val apiKeyId = string(obj, "apiKeyId")
        val name = string(obj, "name").orEmpty()
        if (relayId.isNullOrBlank() || !relayId.startsWith("rl_")) {
            throw RelayProvisionException("PROTOCOL_ERROR", "Relay Server returned a malformed relay id.", false)
        }
        if (deviceId.isNullOrBlank()) {
            throw RelayProvisionException("PROTOCOL_ERROR", "Relay Server returned a malformed device id.", false)
        }
        if (apiKeyId == null || RelayBase64.decodeUrl(apiKeyId)?.size != 16) {
            throw RelayProvisionException("PROTOCOL_ERROR", "Relay Server returned a malformed API key id.", false)
        }
        return RelayDeviceIdentity(
            relayId = relayId,
            deviceId = deviceId,
            name = name,
            apiKeyId = apiKeyId,
        )
    }

    fun postLink(
        target: RelayServerTarget,
        linkId: String,
    ) {
        val body =
            buildJsonObject {
                put("linkId", linkId)
            }.toString().toRequestBody(JSON)
        val request =
            Request.Builder()
                .url(linksUrl(target.canonicalBase))
                .header("Authorization", "Bearer ${target.apiKey}")
                .header("Accept", "application/json")
                .post(body)
                .build()
        val (status, text) = execute(request)
        if (status in 200..299) return
        val code = parseObject(text)?.let { string(it, "code") }
        throw when {
            status == 409 || code == "LINK_OWNED" ->
                RelayProvisionException("LINK_OWNED", "This Link belongs to another device. Create a new Link.", false)

            status == 410 || code == "REVOKED" ->
                RelayProvisionException("LINK_REVOKED", "This Link was revoked. Create a new Link.", false)

            code == "LINK_LIMIT" ->
                RelayProvisionException("LINK_LIMIT", "This Relay Server is already at its Link limit. Revoke a Link first.", false)

            status == 429 ->
                RelayProvisionException("RATE_LIMITED", "The Relay Server is rate limiting Link creation. Try again shortly.", true)

            status == 503 ->
                RelayProvisionException("RELAY_UNAVAILABLE", "The Relay Server is unavailable. Try again.", true)

            else -> provisionError(status, text)
        }
    }

    private fun provisionError(
        status: Int,
        text: String,
    ): RelayProvisionException {
        val obj = parseObject(text)
        val code = obj?.let { string(it, "code") }
        val message = obj?.let { string(it, "message") }
        val detail = message?.take(180)
        return when {
            status == 401 ->
                RelayProvisionException(
                    "AUTH",
                    "The Relay Server rejected this Relay API Key. Edit the Relay Server and check the API Key.",
                    false,
                )

            code == "DEVICE_REVOKED" ->
                RelayProvisionException(
                    "DEVICE_REVOKED",
                    "This device was revoked on the Relay Server. Add a new device there and enter its Relay API Key.",
                    false,
                )

            status == 403 ->
                RelayProvisionException(
                    "FORBIDDEN",
                    detail ?: "The Relay Server refused this request. Check its settings.",
                    false,
                )

            status == 404 ->
                RelayProvisionException(
                    "UNSUPPORTED_RELAY_SERVER",
                    "This Relay Server does not support Share Key VFS.",
                    false,
                )

            status == 429 ->
                RelayProvisionException("RATE_LIMITED", "The Relay Server is rate limiting requests. Try again shortly.", true)

            status in 500..599 ->
                RelayProvisionException(
                    "RELAY_UNAVAILABLE",
                    detail ?: "The Relay Server is unavailable. Try again.",
                    true,
                )

            else ->
                RelayProvisionException(
                    "RELAY_REQUEST_FAILED",
                    detail ?: "Could not talk to the Relay Server (HTTP $status).",
                    false,
                )
        }
    }

    private fun execute(request: Request): Pair<Int, String> {
        val response =
            try {
                client.newCall(request).execute()
            } catch (error: Exception) {
                throw RelayProvisionException(
                    "RELAY_UNREACHABLE",
                    "Could not reach the Relay Server: ${error.message ?: "network error"}",
                    true,
                )
            }
        response.use {
            val body = runCatching { it.body?.string().orEmpty() }.getOrDefault("")
            return it.code to body
        }
    }

    private fun parseObject(text: String): JsonObject? =
        runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()

    private fun string(
        obj: JsonObject,
        name: String,
    ): String? = (obj[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        fun meUrl(baseUrl: String): String = "${baseUrl.trimEnd('/')}/me"

        fun linksUrl(baseUrl: String): String = "${baseUrl.trimEnd('/')}/links"

        fun canonicalBaseUrl(raw: String): String? = RelayServerValidation.canonicalHttpsBaseUrl(raw)

        private fun defaultClient(): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .build()
    }
}
