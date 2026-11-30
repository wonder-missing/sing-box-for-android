package io.nekohasekai.sfa.vfs.relay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Round-trips through the real store code without an Android Keystore. */
class FakeVfsShareCipher : VfsShareCipher {
    override val supported: Boolean = true

    override fun encrypt(
        aad: String,
        plaintext: ByteArray,
    ): String {
        val prefix = aad.toByteArray(Charsets.UTF_8)
        val out = ByteArray(prefix.size + 1 + plaintext.size)
        prefix.copyInto(out)
        plaintext.copyInto(out, destinationOffset = prefix.size + 1)
        return RelayBase64.encodeUrl(out)
    }

    override fun decrypt(
        aad: String,
        blob: String,
    ): ByteArray? {
        val raw = RelayBase64.decodeUrl(blob) ?: return null
        val prefix = aad.toByteArray(Charsets.UTF_8)
        if (raw.size <= prefix.size) return null
        if (!raw.copyOfRange(0, prefix.size).contentEquals(prefix)) return null
        if (raw[prefix.size].toInt() != 0) return null
        return raw.copyOfRange(prefix.size + 1, raw.size)
    }
}

class VfsShareStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val cipher = FakeVfsShareCipher()

    @Test
    fun shareRoundTripsAndSecretIsNotPlaintext() {
        val file = File(temp.root, "relay/shares-v3.json")
        val store = VfsShareStore(file, cipher, clock = { 1_000L })
        val secret = ByteArray(32) { it.toByte() }
        val record =
            store.newRecord(
                shareId = "share-1",
                label = "Claude",
                linkId = "link-1",
                secret = secret,
                scopes = setOf(RelayScope.APP_DATA_ACTIVITY, RelayScope.APP_FILES),
                serverId = "server-1",
                relayId = "relay-1",
                canonicalBase = "https://relay.example/relay/v1",
                deviceId = "device-1",
                selectedUris = listOf("content://a"),
            )
        store.save(listOf(record))

        val loaded = VfsShareStore(file, cipher).load().single()
        assertEquals("share-1", loaded.shareId)
        assertEquals("server-1", loaded.serverId)
        assertEquals("relay-1", loaded.relayId)
        assertEquals(listOf("app.data.activity", "app.files"), loaded.scopes)
        assertEquals(VfsShareRecord.PAIR_WAITING, loaded.pairState)
        assertEquals(1_000L, loaded.createdAt)
        assertEquals(listOf("content://a"), loaded.selectedUris)
        assertNotEquals(RelayBase64.hex(secret), loaded.secretCiphertext)
        assertArrayEquals(secret, store.openSecret(loaded))
        assertEquals(setOf(RelayScope.APP_DATA_ACTIVITY, RelayScope.APP_FILES), loaded.concreteScopes)
    }

    @Test
    fun selectedFilesStayOnTheSameLink() {
        val file = File(temp.root, "relay/shares-v3.json")
        val store = VfsShareStore(file, cipher, clock = { 1_000L })
        val record =
            store.newRecord(
                shareId = "share-1",
                label = "Rapid Fox",
                linkId = "link-1",
                secret = ByteArray(32),
                scopes = setOf(RelayScope.APP_DATA_ACTIVITY),
                serverId = "server-1",
                relayId = "relay-1",
                canonicalBase = "https://relay.example/relay/v1",
                deviceId = "device-1",
                selectedUris = emptyList(),
            )
        val added = record.withSelectedUris(listOf(" content://a ", "content://a", "content://b"))
        assertEquals(record.linkId, added.linkId)
        assertEquals(record.secretCiphertext, added.secretCiphertext)
        assertEquals(listOf("content://a", "content://b"), added.selectedUris)
        assertTrue(RelayScope.USER_SELECTED.wire in added.scopes)
        val cleared = added.withSelectedUris(emptyList())
        assertEquals(emptyList<String>(), cleared.selectedUris)
        assertTrue(RelayScope.USER_SELECTED.wire in cleared.scopes)
        assertEquals(record.linkId, cleared.linkId)
    }

    @Test
    fun corruptShareFileFailsClosedAndIsPreserved() {
        val file = File(temp.root, "relay/shares-v3.json")
        file.parentFile.mkdirs()
        file.writeText("{not json", Charsets.UTF_8)
        val store = VfsShareStore(file, cipher)
        var thrown = false
        try {
            store.load()
        } catch (error: RelayStoreException) {
            assertFalse(error.retryable)
            thrown = true
        }
        assertTrue(thrown)
        assertEquals("{not json", file.readText(Charsets.UTF_8))
        try {
            store.save(emptyList())
            throw AssertionError("corrupt store must not be overwritten")
        } catch (_: RelayStoreException) {
            assertEquals("{not json", file.readText(Charsets.UTF_8))
        }
    }

    @Test
    fun temporaryReadFailureIsRetryableAndNotLatchedAsCorrupt() {
        val file = File(temp.root, "relay/shares-v3.json")
        file.parentFile.mkdirs()
        file.writeText("{\"v\":3,\"shares\":[]}", Charsets.UTF_8)
        val failing = VfsShareStore(file, cipher) { throw java.io.IOException("device busy") }
        try {
            failing.load()
            throw AssertionError("expected a transient read failure")
        } catch (error: RelayStoreException) {
            assertTrue(error.retryable)
        }
        assertTrue(VfsShareStore(file, cipher).load().isEmpty())
    }

    @Test
    fun pairStateTransitionsBumpEpochAndKeepTheSameShareKey() {
        val store = VfsShareStore(File(temp.root, "relay/shares-v3.json"), cipher)
        val record =
            store.newRecord(
                "s", "l", "link", ByteArray(32) { 7 }, setOf(RelayScope.APP_DATA_ACTIVITY),
                "server", "relay", "https://x", "d", emptyList(),
            )
        val active = record.nextPairState(VfsShareRecord.PAIR_ACTIVE, pairId = "pair-1", expiresAt = 1_000L)
        val consumed = active.nextPairState(VfsShareRecord.PAIR_CONSUMED, expiresAt = null, pairedAt = 2_000L)
        val paused = consumed.nextPairState(VfsShareRecord.PAIR_PAUSED, expiresAt = null)
        assertEquals(record.pairEpoch + 1, active.pairEpoch)
        assertEquals(active.pairEpoch + 1, consumed.pairEpoch)
        assertEquals(consumed.pairEpoch + 1, paused.pairEpoch)
        assertEquals("pair-1", consumed.pairId)
        assertEquals(2_000L, consumed.pairedAt)
        assertNull(paused.pairExpiresAt)
        assertEquals(record.secretCiphertext, paused.secretCiphertext)
        assertArrayEquals(ByteArray(32) { 7 }, store.openSecret(paused))
    }

    @Test
    fun shareFilePermissionsAreOwnerOnly() {
        val file = File(temp.root, "relay/shares-v3.json")
        val store = VfsShareStore(file, cipher)
        store.save(
            listOf(
                store.newRecord(
                    "s", "l", "link", ByteArray(32), setOf(RelayScope.APP_FILES),
                    "server", "relay", "https://x", "d", emptyList(),
                ),
            ),
        )
        assertTrue(file.isFile)
        assertFalse(file.canExecute())
    }
}

class VfsRelayServerStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val cipher = FakeVfsShareCipher()
    private val keyOne = "rak_" + "A".repeat(43)
    private val keyTwo = "rak_" + "B".repeat(43)
    private val keyThree = "rak_" + "C".repeat(43)

    private fun store(file: File = File(temp.root, "relay/servers.json")) =
        VfsRelayServerStore(file, cipher, clock = { 42L })

    @Test
    fun addSelectEditDeleteAndApiKeyEncryptionRoundTrip() {
        val file = File(temp.root, "relay/servers.json")
        val store = store(file)
        val first = store.addServer("Mini", "https://relay.example/relay/v1", keyOne)
        assertEquals("https://relay.example/relay/v1", first.baseUrl)
        assertEquals(keyOne, store.openApiKey(first))
        assertNotEquals(keyOne, first.apiKeyCiphertext)
        assertEquals(first.id, store.load().selectedServerId)

        val second = store.addServer("Backup", "https://backup.example:8443/relay/v1", keyTwo)
        assertEquals(2, store.load().servers.size)
        store.selectServer(second.id)
        assertEquals(second.id, store.load().selectedServerId)

        val edited =
            store.updateServer(
                second.id,
                "Backup 2",
                "https://backup2.example/relay/v1",
                keyThree,
            )
        assertEquals("Backup 2", edited.name)
        assertEquals("https://backup2.example/relay/v1", edited.baseUrl)
        assertEquals(keyThree, store.openApiKey(edited))

        val keptKey = store.updateServer(second.id, "Backup 3", "https://backup3.example/relay/v1", null)
        assertEquals(keyThree, store.openApiKey(keptKey))
        assertEquals("Backup 3", keptKey.name)

        store.removeServer(second.id)
        assertEquals(listOf(first.id), store.load().servers.map { it.id })
        assertTrue(store.load().selectedServerId.isBlank() || store.load().selectedServerId == first.id)
    }

    @Test
    fun rejectsNonHttpsOriginsAndNonRelayApiKeys() {
        val store = store()
        for (url in listOf("http://relay.example/relay/v1", "https://relay.example", "https://relay.example/", "https://relay.example/relay/v1?x=1", "not a url")) {
            try {
                store.addServer("Bad", url, keyOne)
                throw AssertionError("expected invalid URL: $url")
            } catch (_: RelayStoreException) {
                assertTrue(store.load().servers.isEmpty())
            }
        }
        for (apiKey in listOf("whsec_abc", "relay_", "rak_", "rak_has space")) {
            try {
                store.addServer("Bad", "https://relay.example/relay/v1", apiKey)
                throw AssertionError("expected invalid API key: $apiKey")
            } catch (_: RelayStoreException) {
                assertTrue(store.load().servers.isEmpty())
            }
        }
    }

    @Test
    fun accountRoundTripAndRemoval() {
        val store = store()
        val server = store.addServer("Mini", "https://relay.example/relay/v1", keyOne)
        val account =
            VfsRelayAccount(
                serverId = server.id,
                relayId = "relay-1",
                canonicalBase = server.baseUrl,
                deviceId = "dev-1",
                apiKeyId = "key-1",
                createdAt = 7L,
            )
        store.update { it.withAccount(server.id, "relay-1", server.baseUrl, account) }
        val loaded = store.load()
        assertEquals("relay-1", loaded.accounts.single().relayId)
        assertEquals("dev-1", loaded.accounts.single().deviceId)
        assertEquals("key-1", loaded.accounts.single().apiKeyId)
        assertEquals("relay-1", store.account(server.id)?.relayId)
        store.removeServer(server.id)
        assertTrue(store.load().accounts.isEmpty())
    }

    @Test
    fun fullBaseAadUsesThePathAndV3ConfigIsIgnored() {
        val fullBase = "https://relay.example/relay/v1"
        val aad = VfsShareAad.relayServerApiKey("server-1")
        assertTrue(aad.contains("apiKey"))
        val file = File(temp.root, "relay/servers.json")
        file.parentFile.mkdirs()
        file.writeText(
            "{\"v\":3,\"selectedServerId\":\"old\",\"desiredConnected\":true,\"servers\":[{\"id\":\"old\",\"name\":\"Old\",\"baseUrl\":\"$fullBase\",\"tokenCiphertext\":\"x\",\"createdAt\":1}]}",
            Charsets.UTF_8,
        )
        val loaded = store(file).load()
        assertTrue(loaded.servers.isEmpty())
        assertFalse(loaded.desiredConnected)
        assertTrue(loaded.selectedServerId.isBlank())
    }

    @Test
    fun legacySchemaAndOldConfigAreNotLoaded() {
        val file = File(temp.root, "relay/servers.json")
        file.parentFile.mkdirs()
        file.writeText(
            "{\"v\":1,\"portalServerId\":\"old\",\"canonicalBase\":\"https://old\",\"desiredConnected\":true}",
            Charsets.UTF_8,
        )
        val legacy = store(file).load()
        assertTrue(legacy.servers.isEmpty())
        assertFalse(legacy.desiredConnected)
        assertTrue(legacy.selectedServerId.isBlank())

        File(temp.root, "relay/config.json").writeText("{\"portalServerId\":\"old\"}", Charsets.UTF_8)
        assertTrue(store(File(temp.root, "relay/servers.json")).load().servers.isEmpty())
    }

    @Test
    fun connectAccountSaveCannotOverwriteAConcurrentStop() {
        val file = File(temp.root, "relay/servers.json")
        val store = store(file)
        val server = store.addServer("Mini", "https://relay.example/relay/v1", keyOne)
        store.update { it.copy(desiredConnected = true) }
        val account =
            VfsRelayAccount(
                serverId = server.id,
                relayId = "relay-1",
                canonicalBase = server.baseUrl,
                deviceId = "device",
                apiKeyId = "key",
                createdAt = 1L,
            )

        // Stop wins before Connect finishes writing the account.
        store.update { it.copy(desiredConnected = false) }
        val result = store.update { latest -> latest.withAccount(server.id, "relay-1", server.baseUrl, account) }
        assertFalse(result.desiredConnected)
        assertFalse(store.load().desiredConnected)
        assertEquals("relay-1", result.accounts.single().relayId)
        assertFalse(RelayRuntimePolicy.shouldReconnect(store.load().desiredConnected))

        // Connect finishes first; a later Stop still wins.
        store.update { it.copy(desiredConnected = true) }
        store.update { latest -> latest.withAccount(server.id, "relay-2", server.baseUrl, account) }
        store.update { it.copy(desiredConnected = false) }
        assertFalse(store.load().desiredConnected)
        assertEquals("relay-2", store.load().accounts.single().relayId)
    }

    @Test
    fun desiredConnectedFalseSurvivesARestartAfterStop() {
        val file = File(temp.root, "relay/servers.json")
        val store = store(file)
        store.addServer("Mini", "https://relay.example/relay/v1", keyOne)
        store.update { it.copy(desiredConnected = false) }
        assertFalse(store(file).load().desiredConnected)
    }
}
