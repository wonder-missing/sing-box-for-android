package io.nekohasekai.sfa.vfs.relay

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

@Serializable
data class VfsShareRecord(
    val shareId: String,
    val label: String = "",
    val linkId: String,
    val secretCiphertext: String,
    val scopes: List<String>,
    val serverId: String,
    val relayId: String,
    val canonicalBase: String,
    val deviceId: String,
    val generation: Long = 0,
    val registrationState: String = STATE_PENDING,
    val registeredAt: Long? = null,
    val pairEpoch: Long = 0,
    val pairId: String? = null,
    val pairState: String = PAIR_WAITING,
    val pairExpiresAt: Long? = null,
    val stopped: Boolean = false,
    val revokingAt: Long? = null,
    val createdAt: Long,
    val pairedAt: Long? = null,
    val lastUsedAt: Long? = null,
    val expiresAt: Long? = null,
    val revokedAt: Long? = null,
    val selectedUris: List<String> = emptyList(),
    val lastError: String? = null,
) {
    val concreteScopes: Set<RelayScope>
        get() = RelayScope.parseAll(scopes)

    val isRevoked: Boolean
        get() = revokedAt != null || registrationState == STATE_FAILED

    companion object {
        const val STATE_PENDING = "pending"
        const val STATE_REGISTERED = "registered"
        const val STATE_FAILED = "failed"

        const val PAIR_WAITING = "waiting"
        const val PAIR_ACTIVE = "active"
        const val PAIR_CONSUMED = "consumed"
        const val PAIR_PAUSED = "paused"
        const val PAIR_EXPIRED = "expired"
    }
}

/**
 * Every pair-state transition bumps pairEpoch exactly once, so a late Relay
 * retry can never roll back a New code or Stop.
 */
/**
 * Replace the picked files on an existing Link. The Share Key does not change.
 * The first file turns on `user.selected`; clearing the list leaves that scope
 * in place so `/selected` stays a root.
 */
fun VfsShareRecord.withSelectedUris(uris: List<String>): VfsShareRecord {
    val distinct = uris.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    val nextScopes = concreteScopes.toMutableSet()
    if (distinct.isNotEmpty()) nextScopes += RelayScope.USER_SELECTED
    return copy(
        selectedUris = distinct,
        scopes = RelayRoots.scopesSorted(nextScopes),
    )
}

fun VfsShareRecord.nextPairState(
    state: String,
    pairId: String? = this.pairId,
    expiresAt: Long? = this.pairExpiresAt,
    pairedAt: Long? = this.pairedAt,
): VfsShareRecord =
    copy(
        pairState = state,
        pairId = pairId,
        pairExpiresAt = expiresAt,
        pairedAt = pairedAt,
        pairEpoch = pairEpoch + 1,
    )

@Serializable
private data class VfsShareFile(
    val v: Int = 3,
    val shares: List<VfsShareRecord> = emptyList(),
)

class VfsShareStore(
    private val file: File,
    private val cipher: VfsShareCipher,
    private val clock: () -> Long = System::currentTimeMillis,
    private val reader: (File) -> String = { it.readText(Charsets.UTF_8) },
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    @Volatile
    private var corrupt = false

    @Synchronized
    fun load(): List<VfsShareRecord> {
        if (!file.isFile) return emptyList()
        if (corrupt) throw RelayStoreException(corruptMessage())
        val text =
            try {
                reader(file)
            } catch (error: java.io.IOException) {
                // A transient read failure is retryable and must not latch the
                // store as permanently damaged.
                throw RelayStoreException("Could not read the Link list: ${error.message}", retryable = true)
            }
        val decoded =
            runCatching { json.decodeFromString(VfsShareFile.serializer(), text).shares }.getOrNull()
        if (decoded == null) {
            corrupt = true
            throw RelayStoreException(corruptMessage())
        }
        return decoded
    }

    @Synchronized
    fun save(shares: List<VfsShareRecord>) {
        if (corrupt) throw RelayStoreException(corruptMessage())
        if (!cipher.supported) throw RelayStoreException("Encryption is unavailable on this device.")
        try {
            RelayFiles.writeAtomic(
                file,
                json.encodeToString(VfsShareFile.serializer(), VfsShareFile(shares = shares))
                    .toByteArray(Charsets.UTF_8),
            )
        } catch (error: java.io.IOException) {
            throw RelayStoreException("Could not save the Link list: ${error.message}", retryable = true)
        }
    }

    private fun corruptMessage(): String =
        "The Link list is damaged. The file was left in place; revoke or restore it from a backup before creating new Links."

    fun sealSecret(
        shareId: String,
        secret: ByteArray,
    ): String {
        if (!cipher.supported) throw RelayStoreException("Encryption is unavailable on this device.")
        return cipher.encrypt(VfsShareAad.shareSecret(shareId), secret)
    }

    fun openSecret(record: VfsShareRecord): ByteArray =
        cipher.decrypt(VfsShareAad.shareSecret(record.shareId), record.secretCiphertext)
            ?: throw RelayStoreException("Could not decrypt this Link. Its Keystore key is gone.")

    fun newRecord(
        shareId: String,
        label: String,
        linkId: String,
        secret: ByteArray,
        scopes: Set<RelayScope>,
        serverId: String,
        relayId: String,
        canonicalBase: String,
        deviceId: String,
        selectedUris: List<String>,
    ): VfsShareRecord =
        VfsShareRecord(
            shareId = shareId,
            label = label,
            linkId = linkId,
            secretCiphertext = sealSecret(shareId, secret),
            scopes = RelayRoots.scopesSorted(scopes),
            serverId = serverId,
            relayId = relayId,
            canonicalBase = canonicalBase,
            deviceId = deviceId,
            generation = 0,
            registrationState = VfsShareRecord.STATE_PENDING,
            pairState = VfsShareRecord.PAIR_WAITING,
            createdAt = clock(),
            selectedUris = selectedUris,
        )
}

@Serializable
data class VfsRelayServer(
    val id: String,
    val name: String,
    val baseUrl: String,
    val apiKeyCiphertext: String,
    val createdAt: Long,
)

@Serializable
data class VfsRelayAccount(
    val serverId: String,
    val relayId: String,
    val canonicalBase: String,
    val deviceId: String,
    val apiKeyId: String,
    val createdAt: Long,
)

/**
 * v4 is the Relay API Key schema. Legacy configs are deliberately not loaded
 * or migrated.
 */
@Serializable
data class VfsRelayServerFile(
    val v: Int = SCHEMA_VERSION,
    val selectedServerId: String = "",
    val desiredConnected: Boolean = false,
    val servers: List<VfsRelayServer> = emptyList(),
    val accounts: List<VfsRelayAccount> = emptyList(),
) {
    fun server(id: String): VfsRelayServer? = servers.firstOrNull { it.id == id }

    fun selectedServer(): VfsRelayServer? = server(selectedServerId)

    companion object {
        const val SCHEMA_VERSION = 4
    }
}

/** Adds/replaces the account for one local Relay Server, preserving all other state. */
fun VfsRelayServerFile.withAccount(
    serverId: String,
    relayId: String,
    canonicalBase: String,
    account: VfsRelayAccount,
): VfsRelayServerFile =
    copy(
        accounts =
            accounts.filterNot { it.serverId == serverId } +
                account.copy(relayId = relayId, canonicalBase = canonicalBase),
    )

object RelayServerValidation {
    const val MAX_NAME = 64
    const val MAX_URL = 300
    const val MAX_API_KEY = 512
    const val API_KEY_PREFIX = "rak_"

    /**
     * The Relay Server page shows a full API base such as
     * `https://host/relay/v1`. Origin-only URLs are rejected: silently adding
     * a default path is not part of the contract.
     */
    fun canonicalHttpsBaseUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
        if (trimmed.length > MAX_URL) return null
        val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        val host = uri.host ?: return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        val path = uri.rawPath.orEmpty().trimEnd('/')
        if (path.isEmpty() || path == "/" || path.startsWith("//")) return null
        val scheme = uri.scheme.lowercase(java.util.Locale.US)
        val authority =
            if (uri.port == -1 || uri.port == 443) {
                host.lowercase(java.util.Locale.US)
            } else {
                "${host.lowercase(java.util.Locale.US)}:${uri.port}"
            }
        return "$scheme://$authority$path"
    }

    private val API_KEY_RE = Regex("^rak_[A-Za-z0-9_-]{43}$")

    fun normalizeApiKey(raw: String): String? {
        val key = raw.trim()
        if (key.isEmpty() || key.length > MAX_API_KEY) return null
        if (key.any { it == '\n' || it == '\r' || it.isWhitespace() }) return null
        return key.takeIf { API_KEY_RE.matches(it) }
    }

    fun cleanName(
        raw: String,
        fallback: String,
    ): String = raw.trim().take(MAX_NAME).ifBlank { fallback.take(MAX_NAME) }
}

class VfsRelayServerStore(
    private val file: File,
    private val cipher: VfsShareCipher,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    @Synchronized
    fun load(): VfsRelayServerFile {
        if (!file.isFile) return VfsRelayServerFile()
        val text =
            try {
                file.readText(Charsets.UTF_8)
            } catch (error: java.io.IOException) {
                throw RelayStoreException("Could not read Relay Server settings: ${error.message}", retryable = true)
            }
        val decoded =
            runCatching { json.decodeFromString(VfsRelayServerFile.serializer(), text) }.getOrNull()
        val version =
            Regex("\"v\"\\s*:\\s*(\\d+)")
                .find(text)
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()
        if (version != null && version != VfsRelayServerFile.SCHEMA_VERSION) {
            // Legacy config: clean start, no migration.
            return VfsRelayServerFile()
        }
        if (decoded == null) {
            throw RelayStoreException("Relay Server settings are damaged.")
        }
        if (decoded.v != VfsRelayServerFile.SCHEMA_VERSION) {
            return VfsRelayServerFile()
        }
        return decoded
    }

    @Synchronized
    fun save(settings: VfsRelayServerFile) {
        try {
            RelayFiles.writeAtomic(
                file,
                json.encodeToString(VfsRelayServerFile.serializer(), settings).toByteArray(Charsets.UTF_8),
            )
        } catch (error: java.io.IOException) {
            throw RelayStoreException("Could not save Relay Server settings: ${error.message}", retryable = true)
        }
    }

    @Synchronized
    fun update(transform: (VfsRelayServerFile) -> VfsRelayServerFile): VfsRelayServerFile {
        val updated = transform(load())
        save(updated)
        return updated
    }

    fun addServer(
        name: String,
        url: String,
        apiKey: String,
    ): VfsRelayServer {
        val base = RelayServerValidation.canonicalHttpsBaseUrl(url)
            ?: throw RelayStoreException("Relay URL must be a full HTTPS base such as https://relay.example/relay/v1.")
        val cleanApiKey = RelayServerValidation.normalizeApiKey(apiKey)
            ?: throw RelayStoreException("Relay API Key must start with rak_ and contain no spaces.")
        if (!cipher.supported) throw RelayStoreException("Encryption is unavailable on this device.")
        val id = java.util.UUID.randomUUID().toString()
        val server =
            VfsRelayServer(
                id = id,
                name = RelayServerValidation.cleanName(name, base.removePrefix("https://")),
                baseUrl = base,
                apiKeyCiphertext =
                    cipher.encrypt(
                        VfsShareAad.relayServerApiKey(id),
                        cleanApiKey.toByteArray(Charsets.UTF_8),
                    ),
                createdAt = clock(),
            )
        update { latest ->
            latest.copy(
                servers = latest.servers + server,
                selectedServerId = if (latest.selectedServerId.isBlank()) id else latest.selectedServerId,
            )
        }
        return server
    }

    fun updateServer(
        id: String,
        name: String,
        url: String,
        apiKey: String?,
    ): VfsRelayServer {
        val base = RelayServerValidation.canonicalHttpsBaseUrl(url)
            ?: throw RelayStoreException("Relay URL must be a full HTTPS base such as https://relay.example/relay/v1.")
        var updated: VfsRelayServer? = null
        update { latest ->
            val current = latest.server(id) ?: throw RelayStoreException("Relay Server not found.")
            val ciphertext =
                if (apiKey.isNullOrBlank()) {
                    current.apiKeyCiphertext
                } else {
                    val cleanApiKey = RelayServerValidation.normalizeApiKey(apiKey)
                        ?: throw RelayStoreException("Relay API Key must start with rak_ and contain no spaces.")
                    cipher.encrypt(
                        VfsShareAad.relayServerApiKey(id),
                        cleanApiKey.toByteArray(Charsets.UTF_8),
                    )
                }
            updated =
                current.copy(
                    name = RelayServerValidation.cleanName(name, base.removePrefix("https://")),
                    baseUrl = base,
                    apiKeyCiphertext = ciphertext,
                )
            latest.copy(servers = latest.servers.map { if (it.id == id) updated else it })
        }
        return updated!!
    }

    fun removeServer(id: String) {
        update { latest ->
            latest.copy(
                servers = latest.servers.filterNot { it.id == id },
                selectedServerId = if (latest.selectedServerId == id) "" else latest.selectedServerId,
                accounts = latest.accounts.filterNot { it.serverId == id },
            )
        }
    }

    fun selectServer(id: String) {
        update { latest ->
            require(latest.server(id) != null) { "Relay Server not found." }
            latest.copy(selectedServerId = id)
        }
    }

    fun setDesiredConnected(desired: Boolean) {
        update { it.copy(desiredConnected = desired) }
    }

    fun openApiKey(server: VfsRelayServer): String? =
        cipher.decrypt(
            VfsShareAad.relayServerApiKey(server.id),
            server.apiKeyCiphertext,
        )?.toString(Charsets.UTF_8)

    fun account(serverId: String): VfsRelayAccount? = load().accounts.firstOrNull { it.serverId == serverId }
}

class RelayStoreException(message: String, val retryable: Boolean = false) : Exception(message)

internal object RelayFiles {
    fun writeAtomic(
        file: File,
        bytes: ByteArray,
    ) {
        val parent = file.parentFile ?: throw RelayStoreException("Could not save VFS state.")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw RelayStoreException("Could not create the VFS state directory.")
        }
        val tmp = File(parent, file.name + ".tmp")
        FileOutputStream(tmp).use { output ->
            output.write(bytes)
            output.flush()
            runCatching { output.fd.sync() }
        }
        relaxPermissions(tmp)
        if (!tmp.renameTo(file)) {
            file.writeBytes(bytes)
            tmp.delete()
        }
        relaxPermissions(file)
    }

    private fun relaxPermissions(file: File) {
        runCatching {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
        }
    }
}
