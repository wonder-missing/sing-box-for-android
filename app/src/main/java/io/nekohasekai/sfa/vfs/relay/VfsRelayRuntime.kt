package io.nekohasekai.sfa.vfs.relay

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.bg.VfsSharingService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.yield
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class VfsRelayShareView(
    val shareId: String,
    val serverId: String,
    val label: String,
    val linkId: String,
    val status: String,
    val scopes: List<String>,
    val pairedAt: Long?,
    val lastUsedAt: Long?,
    val pairExpiresAt: Long?,
    val error: String? = null,
    val stopped: Boolean = false,
    val selectedUris: List<String> = emptyList(),
)

sealed interface VfsRelayState {
    data object Idle : VfsRelayState

    data class Connecting(val message: String = "") : VfsRelayState

    data class Connected(
        val shares: List<VfsRelayShareView>,
        val totalBytesSent: Long,
        val totalBytesReceived: Long,
        val uplinkBps: Long,
        val downlinkBps: Long,
    ) : VfsRelayState

    data class Backoff(
        val message: String,
        val retryAtMs: Long,
    ) : VfsRelayState

    data class Error(
        val message: String,
        val actionable: String? = null,
        val resetRecommended: Boolean = false,
    ) : VfsRelayState
}

data class VfsRelayServerView(
    val id: String,
    val name: String,
    val endpoint: String,
    val selected: Boolean,
)

data class VfsPairingUi(
    val shareId: String,
    val linkId: String,
    val code: String,
    val expiresAt: Long,
)

/**
 * Process-wide Share Key VFS provider. One WebSocket carries every Link for the
 * currently selected Relay Server. All state transitions persist before the network
 * ack where the contract requires it; the Pairing Code itself stays in memory.
 */
object VfsRelayRuntime {
    private const val SHARE_FILE_NAME = "relay/shares-v3.json"
    private const val SERVER_FILE_NAME = "relay/servers.json"
    private const val CONTROL_TIMEOUT_MS = 5_000L
    private const val PAIR_TTL_SECONDS = 300L
    private const val LAST_USED_THROTTLE_MS = 5L * 60L * 1000L
    private const val RESPONSE_CACHE_MS = 120_000L
    private const val MAX_SHARES = 8

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()
    private val codes = VfsPairingCodes()
    private val nonces = RelayNonceCache()
    private val pendingControls = ConcurrentHashMap<String, CompletableDeferred<Any>>()
    private val linkLocks = ConcurrentHashMap<String, Mutex>()
    private val streamLocks = ConcurrentHashMap<String, Mutex>()
    private val responseCache = ConcurrentHashMap<String, CachedResponse>()
    private val pairResponseCache = ConcurrentHashMap<String, CachedResponse>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val revokedLinkIds = ConcurrentHashMap.newKeySet<String>()
    private val linkGate = RelayLinkGate()
    private val pairLimiter = RelayPairRateLimiter()
    private val sourceCache = ConcurrentHashMap<String, VfsRelaySource>()
    private val activationJobs = ConcurrentHashMap<String, Job>()
    private val traffic = VfsTrafficMeter()
    private val dataRequests = AtomicLong(0)
    private val dataErrors = AtomicLong(0)
    private val pairRequests = AtomicLong(0)
    private val pairErrors = AtomicLong(0)
    private val processStartedAt = System.currentTimeMillis()

    private val _state = MutableStateFlow<VfsRelayState>(VfsRelayState.Idle)
    val state: StateFlow<VfsRelayState> = _state.asStateFlow()

    private val _shares = MutableStateFlow<List<VfsRelayShareView>>(emptyList())
    val shares: StateFlow<List<VfsRelayShareView>> = _shares.asStateFlow()

    private val _servers = MutableStateFlow<List<VfsRelayServerView>>(emptyList())
    val servers: StateFlow<List<VfsRelayServerView>> = _servers.asStateFlow()

    private val _selectedServerId = MutableStateFlow("")
    val selectedServerId: StateFlow<String> = _selectedServerId.asStateFlow()

    @Volatile private var appContext: Context? = null
    @Volatile private var egressInstance: VfsRelayEgress? = null
    @Volatile private var provisionerInstance: VfsRelayApiKeyProvisioner? = null
    @Volatile private var shareStore: VfsShareStore? = null
    @Volatile private var shareRepository: VfsShareRepository? = null
    @Volatile private var storeBlocked = false
    @Volatile private var serverStore: VfsRelayServerStore? = null
    @Volatile private var client: VfsRelayClient? = null
    @Volatile private var target: RelayServerTarget? = null
    @Volatile private var relayApiKey: String? = null
    @Volatile private var clientGeneration = 0
    @Volatile private var manualClose = false
    @Volatile private var attachedToService = false
    @Volatile private var lastInboundAt = 0L
    private var reconnectJob: Job? = null
    private var heartbeatJob: Job? = null
    private var trafficJob: Job? = null
    private var expiryJobs = ConcurrentHashMap<String, Job>()
    private var reconnectAttempt = 0

    fun isAvailable(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N

    fun ensure(context: Context) {
        if (appContext != null) return
        synchronized(this) {
            if (appContext != null) return
            val app = context.applicationContext
            val base = File(app.noBackupFilesDir, "vfs")
            val cipher = VfsShareCipherFactory.create()
            val shares = VfsShareStore(File(base, SHARE_FILE_NAME), cipher)
            shareStore = shares
            shareRepository = VfsShareRepository(shares)
            serverStore = VfsRelayServerStore(File(base, SERVER_FILE_NAME), cipher)
            val egress = VfsRelayEgress()
            egressInstance = egress
            provisionerInstance = VfsRelayApiKeyProvisioner(egress.httpClient())
            appContext = app
            VfsRelayDiagnostics.initialize(File(app.filesDir, "diagnostics"))
            VfsRelayDiagnostics.setSnapshotProvider(::diagnosticsSnapshot)
            VfsRelayDiagnostics.record("runtime_ready", code = BuildConfig.VERSION_NAME)
            try {
                publishServers()
                normalizeAfterProcessDeath()
            } catch (error: RelayStoreException) {
                storeBlocked = !error.retryable
                VfsRelayDiagnostics.record(
                    "store_error",
                    code = if (error.retryable) "retryable" else "corrupt",
                    detail = error.message,
                )
                _state.value =
                    if (error.retryable) {
                        VfsRelayState.Error(
                            error.message ?: "Link storage is temporarily unavailable.",
                            "Open VFS to retry. If this persists, check free space and file permissions.",
                        )
                    } else {
                        VfsRelayState.Error(
                            error.message ?: "The Link list is damaged.",
                            "Reset VFS data, or restore the relay state under noBackupFilesDir/vfs/relay from a backup.",
                            resetRecommended = true,
                        )
                    }
            }
        }
    }

    /** Called from Application.onCreate; reconnect while Shares still need serving. */
    fun onAppStart(context: Context) {
        if (!isAvailable()) return
        ensure(context)
        val settings = serverStore?.load() ?: return
        val server = settings.selectedServer() ?: return
        val activeShares =
            runCatching {
                RelayRuntimePolicy.currentServerActiveShares(
                    repository().load(),
                    server.id,
                    server.baseUrl,
                )
            }.getOrNull() ?: return
        VfsRelayDiagnostics.record(
            "app_start",
            code =
                when {
                    !settings.desiredConnected -> "stopped"
                    RelayRuntimePolicy.shouldServe(activeShares.size) -> "serve"
                    else -> "idle"
                },
        )
        if (!RelayRuntimePolicy.shouldReconnectOnAppStart(settings.desiredConnected, activeShares.size)) {
            if (settings.desiredConnected && !RelayRuntimePolicy.shouldServe(activeShares.size)) {
                runCatching { serverStore?.update { it.copy(desiredConnected = false) } }
            }
            return
        }
        scope.launch {
            runCatching { connectInternal(context.applicationContext, auto = true) }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    if (error is RelayProvisionException && !error.retryable) {
                        serverStore?.update { it.copy(desiredConnected = false) }
                        _state.value =
                            VfsRelayState.Error(
                                error.message ?: "Connection failed",
                                resetRecommended = isResetRecommended(error),
                            )
                    } else {
                        scheduleReconnect(context.applicationContext, error.message ?: "Connection failed")
                    }
                }
        }
    }

    suspend fun addServer(
        context: Context,
        name: String,
        url: String,
        apiKey: String,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensure(context)
                serverStore!!.addServer(name, url, apiKey)
                publishServers()
            }
        }

    suspend fun updateServer(
        context: Context,
        serverId: String,
        name: String,
        url: String,
        apiKey: String?,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensure(context)
                serverStore!!.updateServer(serverId, name, url, apiKey)
                publishServers()
            }
        }

    suspend fun selectServer(
        context: Context,
        serverId: String,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensure(context)
                val settings = serverStore!!.load()
                if (settings.desiredConnected || client?.isOpen() == true) {
                    throw RelayProvisionException(
                        "DISCONNECT_FIRST",
                        "Revoke this Relay Server's Links before switching Relay Servers.",
                        false,
                    )
                }
                serverStore!!.selectServer(serverId)
                publishServers()
            }
        }

    suspend fun removeServer(
        context: Context,
        serverId: String,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensure(context)
                val settings = serverStore!!.load()
                if (settings.selectedServerId == serverId && (settings.desiredConnected || client?.isOpen() == true)) {
                    throw RelayProvisionException(
                        "DISCONNECT_FIRST",
                        "Revoke this Relay Server's Links before deleting it.",
                        false,
                    )
                }
                val shares =
                    repository().load().filter {
                        it.serverId == serverId && it.revokedAt == null && it.revokingAt == null
                    }
                if (shares.isNotEmpty()) {
                    throw RelayProvisionException(
                        "SERVER_HAS_SHARES",
                        "This Relay Server still has Links. Revoke them first.",
                        false,
                    )
                }
                serverStore!!.removeServer(serverId)
                publishServers()
            }
        }

    fun selectedServerId(context: Context): String {
        if (!isAvailable()) return ""
        ensure(context)
        return serverStore?.load()?.selectedServerId.orEmpty()
    }

    fun serversForDisplay(): List<VfsRelayServerView> = _servers.value

    suspend fun connect(context: Context): Result<Unit> = withContext(Dispatchers.IO) { connectResult(context) }

    private suspend fun connectResult(context: Context): Result<Unit> =
        runCatching {
            ensure(context)
            checkStore()
            val settings = serverStore!!.load()
            if (settings.selectedServer() == null) {
                throw RelayProvisionException(
                    "NO_SERVER",
                    "Select a Relay Server first.",
                    false,
                )
            }
            serverStore!!.update { it.copy(desiredConnected = true) }
            connectInternal(context.applicationContext, auto = false)
        }.onFailure { error ->
            if (error is CancellationException) throw error
            if (error is RelayProvisionException && !error.retryable) {
                runCatching { serverStore!!.update { it.copy(desiredConnected = false) } }
                _state.value =
                    VfsRelayState.Error(
                        error.message ?: "Connection failed",
                        resetRecommended = isResetRecommended(error),
                    )
            } else if (serverStore?.load()?.desiredConnected == true) {
                scheduleReconnect(context.applicationContext, error.message ?: "Connection failed")
            } else {
                _state.value = VfsRelayState.Idle
            }
        }

    /**
     * Connection follows Shares: keep a session only while the selected Relay
     * Server has a Share to serve. Called when VFS opens; Share creation also
     * brings the session up on demand.
     */
    suspend fun syncServing(context: Context): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensure(context)
                checkStore()
                val settings = serverStore!!.load()
                val server = settings.selectedServer() ?: return@runCatching
                val activeShares =
                    RelayRuntimePolicy.currentServerActiveShares(
                        repository().load(),
                        server.id,
                        server.baseUrl,
                    )
                if (!RelayRuntimePolicy.shouldServe(activeShares.size)) {
                    val relayActive =
                        client?.isOpen() == true ||
                            _state.value is VfsRelayState.Connecting ||
                            _state.value is VfsRelayState.Connected ||
                            _state.value is VfsRelayState.Backoff
                    if (relayActive) {
                        stopIfNoCurrentServerShares(context, server.id, server.baseUrl)
                    } else if (settings.desiredConnected) {
                        serverStore!!.update { it.copy(desiredConnected = false) }
                    }
                    return@runCatching
                }
                val notStopped = activeShares.count { !it.stopped }
                if (!RelayRuntimePolicy.shouldStartSession(notStopped)) {
                    return@runCatching
                }
                if (!settings.desiredConnected) {
                    serverStore!!.update { it.copy(desiredConnected = true) }
                }
                if (client?.isOpen() == true) {
                    publishConnected()
                } else {
                    connectResult(context.applicationContext).getOrThrow()
                }
            }
        }

    /**
     * Verifies a saved Relay Server without creating a Link or opening the
     * provider socket. The Relay API Key only reaches the configured origin.
     */
    suspend fun testServer(
        context: Context,
        serverId: String,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensure(context)
                checkStore()
                val settings = serverStore!!.load()
                val server =
                    settings.server(serverId)
                        ?: throw RelayProvisionException("NO_SERVER", "Relay Server not found.", false)
                val apiKey =
                    serverStore!!.openApiKey(server)
                        ?: throw RelayProvisionException(
                            "INVALID_API_KEY",
                            "Could not read this Relay Server's API Key. Edit the Relay Server and enter the API Key again.",
                            false,
                        )
                val target = provisioner().targetOf(server, apiKey)
                val identity =
                    withContext(Dispatchers.IO) {
                        provisioner().me(target)
                    }
                val account =
                    VfsRelayAccount(
                        serverId = server.id,
                        relayId = identity.relayId,
                        canonicalBase = target.canonicalBase,
                        deviceId = identity.deviceId,
                        apiKeyId = identity.apiKeyId,
                        createdAt =
                            settings.accounts.firstOrNull { it.serverId == serverId }?.createdAt
                                ?: System.currentTimeMillis(),
                    )
                serverStore!!.update { current ->
                    current.withAccount(server.id, identity.relayId, target.canonicalBase, account)
                }
                Unit
            }
        }

    private suspend fun connectInternal(
        context: Context,
        auto: Boolean,
    ): Unit =
        gate.withLock {
            if (!isAvailable()) throw RelayProvisionException("UNSUPPORTED", "VFS needs Android 7.0 or newer.", false)
            checkStore()
            val settings = serverStore!!.load()
            val server =
                settings.selectedServer()
                    ?: throw RelayProvisionException("NO_SERVER", "Select a Relay Server first.", false)
            if (!settings.desiredConnected) {
                _state.value = VfsRelayState.Idle
                return@withLock
            }
            if (client?.isOpen() == true) {
                publishConnected()
                return@withLock
            }
            VfsRelayDiagnostics.record("connect_start", code = server.id, detail = server.name)
            _state.value = VfsRelayState.Connecting("Contacting the Relay Server")
            if (RelayForegroundGuard.blocked(VfsSharingService.start(context), true)) {
                VfsRelayDiagnostics.record(
                    "fgs_blocked",
                    code = RelayForegroundGuard.BLOCKED,
                )
                throw RelayProvisionException(
                    "FOREGROUND_SERVICE_BLOCKED",
                    "Android blocked the sharing notification, so sharing is stopped. Open VFS to retry.",
                    true,
                )
            }
            val apiKey =
                serverStore!!.openApiKey(server)
                    ?: throw RelayProvisionException(
                        "INVALID_API_KEY",
                        "Could not read this Relay Server's API Key. Edit the Relay Server and enter the API Key again.",
                        false,
                    )
            val resolved = provisioner().targetOf(server, apiKey)
            val account =
                serverStore!!.account(resolved.serverId)
                    ?.takeIf { it.canonicalBase == resolved.canonicalBase }
            val identity =
                withContext(Dispatchers.IO) {
                    provisioner().me(resolved)
                }
            VfsRelayDiagnostics.record(
                "relay_identity",
                code = identity.apiKeyId,
                detail = identity.name,
            )
            val newAccount =
                VfsRelayAccount(
                    serverId = resolved.serverId,
                    relayId = identity.relayId,
                    canonicalBase = resolved.canonicalBase,
                    deviceId = identity.deviceId,
                    apiKeyId = identity.apiKeyId,
                    createdAt = account?.createdAt ?: System.currentTimeMillis(),
                )
            val latest =
                serverStore!!.update { current ->
                    current.withAccount(
                        resolved.serverId,
                        identity.relayId,
                        resolved.canonicalBase,
                        newAccount,
                    )
                }
            if (!latest.desiredConnected) {
                _state.value = VfsRelayState.Idle
                return@withLock
            }
            val latestServer = latest.selectedServer()
            if (latestServer == null ||
                latestServer.id != resolved.serverId ||
                latestServer.baseUrl != resolved.canonicalBase
            ) {
                _state.value = VfsRelayState.Idle
                return@withLock
            }
            target = resolved
            relayApiKey = apiKey
            lastInboundAt = System.currentTimeMillis()
            manualClose = false
            if (RelayForegroundGuard.blocked(started = true, serviceActive = VfsSharingService.isActive())) {
                VfsRelayDiagnostics.record(
                    "fgs_blocked",
                    code = RelayForegroundGuard.BLOCKED,
                )
                throw RelayProvisionException(
                    "FOREGROUND_SERVICE_BLOCKED",
                    "Android stopped the sharing notification, so sharing is stopped. Open VFS to retry.",
                    true,
                )
            }
            openSocket(context, resolved, apiKey, auto)
        }

    private suspend fun openSocket(
        context: Context,
        target: RelayServerTarget,
        apiKey: String,
        auto: Boolean,
    ) {
        val url = relayProviderUrl(target.canonicalBase)
            ?: throw RelayProvisionException(
                "INVALID_RELAY_URL",
                "The Relay Server URL must be a full HTTPS base such as https://host/relay/v1.",
                false,
            )
        val generation = ++clientGeneration
        val opened = CompletableDeferred<Boolean>()
        val created =
            VfsRelayClient(
                relayUrl = url,
                apiKey = apiKey,
                client = egress().relayClient(),
                listener =
                    object : VfsRelayClientListener {
                        override fun onRelayOpen() {
                            if (generation != clientGeneration) return
                            lastInboundAt = System.currentTimeMillis()
                            VfsRelayDiagnostics.record("socket_open")
                            opened.complete(true)
                            scope.launch {
                                runCatching { onSocketOpen(context, generation, auto) }
                                    .onFailure { failOrRetry(context, it.message ?: "Registration failed") }
                            }
                        }

                        override fun onRelayMessage(text: String) {
                            lastInboundAt = System.currentTimeMillis()
                            traffic.addReceived(text.toByteArray(Charsets.UTF_8).size.toLong())
                            if (generation != clientGeneration) return
                            handleMessage(context, text)
                            if (_state.value is VfsRelayState.Connected) publishConnected()
                        }

                        override fun onRelayClosed(
                            code: Int,
                            reason: String,
                        ) {
                            if (generation != clientGeneration) return
                            onSocketGone(context, code, reason)
                        }

                        override fun onRelayFailure(message: String) {
                            if (generation != clientGeneration) return
                            onSocketGone(context, null, message)
                        }
                    },
            )
        client = created
        created.start()
        val ready = withTimeoutOrNull(20_000L) { opened.await() } == true
        if (!ready) {
            VfsRelayDiagnostics.record("socket_open_timeout")
            created.close(1001, "open timeout")
            client = null
            throw RelayProvisionException(
                "RELAY_UNREACHABLE",
                "Could not open the Relay Server connection. Check the Relay Server and network connection.",
                true,
            )
        }
        // onRelayOpen() completes `opened` before onSocketOpen() finishes
        // registration. Callers such as Share creation must not observe a
        // half-open client as Connected; wait for registration to settle.
        val settled =
            withTimeoutOrNull(20_000L) {
                _state.first {
                    it is VfsRelayState.Connected ||
                        it is VfsRelayState.Error ||
                        it is VfsRelayState.Backoff ||
                        it is VfsRelayState.Idle
                }
            }
        if (settled !is VfsRelayState.Connected) {
            VfsRelayDiagnostics.record(
                "registration_not_ready",
                code = settled?.let(::relayStateCode),
                detail = (settled as? VfsRelayState.Error)?.message,
            )
            created.close(1001, "not ready")
            client = null
            throw RelayProvisionException(
                "RELAY_UNREACHABLE",
                (settled as? VfsRelayState.Error)?.message
                    ?: "The Relay Server connection is not ready. Check the Relay Server and network connection.",
                true,
            )
        }
        if (manualClose || serverStore?.load()?.desiredConnected != true) {
            created.close(1000, "sharing stopped")
            client = null
            _state.value = VfsRelayState.Idle
        }
    }

    private suspend fun onSocketOpen(
        context: Context,
        generation: Int,
        auto: Boolean,
    ) {
        if (manualClose || serverStore?.load()?.desiredConnected != true) {
            client?.close(1000, "sharing stopped")
            return
        }
        _state.value = VfsRelayState.Connecting("Registering Links")
        VfsRelayDiagnostics.record("registration_start")
        registerAll(context, generation)
        VfsRelayDiagnostics.record("registration_finished")
        if (serverStore?.load()?.desiredConnected != true) return
        if (generation != clientGeneration) return
        reconnectAttempt = 0
        publishConnected()
        startHeartbeat(context, generation)
    }

    private suspend fun registerAll(
        context: Context,
        generation: Int,
    ) {
        val settings = serverStore!!.load()
        val server = settings.selectedServer() ?: return
        val records = repository().load()
        for (record in records) {
            if (generation != clientGeneration) return
            if (record.serverId != server.id || record.canonicalBase != server.baseUrl) {
                continue
            }
            if (record.revokedAt != null || record.revokingAt != null) {
                if (sendUnregisterBestEffort(record.linkId, "revoked")) repository().remove(record.shareId)
                if (stopIfNoCurrentServerShares(context, server.id, server.baseUrl)) return
                continue
            }
            if (record.registrationState == VfsShareRecord.STATE_FAILED) continue
            val account = serverStore!!.account(server.id)
            val prepared =
                if (account != null &&
                    (record.relayId != account.relayId || record.deviceId != account.deviceId)
                ) {
                    repository().update(record.shareId) {
                        it.copy(relayId = account.relayId, deviceId = account.deviceId)
                    } ?: record
                } else {
                    record
                }
            if (prepared.registrationState != VfsShareRecord.STATE_REGISTERED || prepared.registeredAt == null) {
                if (relayApiKey == null) continue
                target?.let { current ->
                    runCatching {
                        withContext(Dispatchers.IO) {
                            provisioner().postLink(current, prepared.linkId)
                        }
                    }
                        .onSuccess {
                            VfsRelayDiagnostics.record("link_posted", linkId = prepared.linkId)
                            repository().update(prepared.shareId) {
                                it.copy(
                                    registrationState = VfsShareRecord.STATE_REGISTERED,
                                    registeredAt = it.registeredAt ?: System.currentTimeMillis(),
                                    lastError = null,
                                )
                            }
                        }
                        .onFailure { error ->
                            VfsRelayDiagnostics.record(
                                "link_post_failed",
                                linkId = prepared.linkId,
                                code = relayErrorCode(error),
                                detail = error.message,
                            )
                            if (error is RelayProvisionException && !error.retryable) {
                                repository().update(prepared.shareId) {
                                    it.copy(
                                        registrationState = VfsShareRecord.STATE_FAILED,
                                        lastError = error.message,
                                    )
                                }
                            }
                        }
                }
            }
            val current = latestShare(prepared.shareId) ?: prepared
            if (current.registrationState != VfsShareRecord.STATE_REGISTERED) continue
            registerLink(current, generation)
        }
    }

    private suspend fun registerLink(
        record: VfsShareRecord,
        generation: Int,
        retried: Boolean = false,
    ) {
        if (generation != clientGeneration) return
        val updated =
            repository().update(record.shareId) {
                it.copy(generation = it.generation + 1, lastError = null)
            } ?: return
        val nextGeneration = updated.generation
        val controlId = RelayCrypto.randomToken(16)
        val json =
            RelayWire.registerControl(
                controlId, updated.linkId, updated.deviceId, nextGeneration,
            )
        when (val result = sendControlAwait(controlId, json, CONTROL_TIMEOUT_MS)) {
            is RelayIncoming.Ack -> {
                linkGate.onRegisterAck(updated.linkId)
                VfsRelayDiagnostics.record("link_registered", linkId = updated.linkId)
                repository().update(updated.shareId) {
                    it.copy(
                        registrationState = VfsShareRecord.STATE_REGISTERED,
                        registeredAt = it.registeredAt ?: System.currentTimeMillis(),
                        lastError = null,
                    )
                }
                sendPairState(latestShare(updated.shareId) ?: updated)
            }

            is RelayIncoming.ControlError -> {
                VfsRelayDiagnostics.record(
                    "link_register_error",
                    linkId = updated.linkId,
                    code = result.code,
                )
                when (result.code) {
                    "STALE_GENERATION" -> {
                        val current = result.currentGeneration ?: (nextGeneration + 1)
                        repository().update(updated.shareId) { it.copy(generation = current) }
                        registerLink(latestShare(updated.shareId) ?: updated, generation, retried)
                    }

                    "LINK_UNKNOWN" -> {
                        if (!retried && relayApiKey != null && target != null) {
                            runCatching {
                                withContext(Dispatchers.IO) {
                                    provisioner().postLink(target!!, updated.linkId)
                                }
                            }
                                .onSuccess {
                                    repository().update(updated.shareId) {
                                        it.copy(
                                            registrationState = VfsShareRecord.STATE_REGISTERED,
                                            registeredAt = it.registeredAt ?: System.currentTimeMillis(),
                                            lastError = null,
                                        )
                                    }
                                    registerLink(latestShare(updated.shareId) ?: updated, generation, retried = true)
                                }
                                .onFailure { error ->
                                    VfsRelayDiagnostics.record(
                                        "link_repost_failed",
                                        linkId = updated.linkId,
                                        code = relayErrorCode(error),
                                        detail = error.message,
                                    )
                                    val permanent = error is RelayProvisionException && !error.retryable
                                    repository().update(updated.shareId) {
                                        it.copy(
                                            registrationState =
                                                if (permanent) {
                                                    VfsShareRecord.STATE_FAILED
                                                } else {
                                                    it.registrationState
                                                },
                                            lastError = error.message
                                                ?: "The Relay Server no longer knows this Link. Create a new Link.",
                                        )
                                    }
                                }
                        } else {
                            repository().update(updated.shareId) {
                                it.copy(
                                    registrationState = VfsShareRecord.STATE_FAILED,
                                    lastError = "The Relay Server no longer knows this Link. Create a new Link.",
                                )
                            }
                        }
                    }

                    "LINK_OWNED" ->
                        repository().update(updated.shareId) {
                            it.copy(
                                registrationState = VfsShareRecord.STATE_FAILED,
                                lastError = "This Link belongs to another device. Revoke it and create a new Link.",
                            )
                        }

                    "REVOKED" ->
                        repository().update(updated.shareId) {
                            it.copy(
                                registrationState = VfsShareRecord.STATE_FAILED,
                                lastError = "The Relay Server revoked this Link. Create a new Link.",
                            )
                        }

                    "DEVICE_MISMATCH" ->
                        repository().update(updated.shareId) {
                            it.copy(
                                registrationState = VfsShareRecord.STATE_FAILED,
                                lastError = "The Relay Server rejected this device identity. Add a new device on the Relay Server and create a new Link.",
                            )
                        }
                }
            }

            else -> {
                // Timeout: leave the Share registered locally and retry on the
                // next connection instead of duplicating a Pairing Code now.
                VfsRelayDiagnostics.record("register_no_ack", linkId = updated.linkId)
            }
        }
    }

    private suspend fun sendPairState(record: VfsShareRecord) {
        if (client?.isOpen() != true) return
        if (!linkGate.canSendPair(record.linkId)) return
        val frame = RelayPairFrames.frameFor(record) ?: return
        sendPairControl(record, frame.pairId, frame.ttlSeconds, frame.state)
    }

    private suspend fun sendPairControl(
        record: VfsShareRecord,
        pairId: String?,
        ttlSeconds: Long?,
        state: String,
    ) {
        val controlId = RelayCrypto.randomToken(16)
        val json = RelayWire.pairControl(controlId, record.linkId, pairId, ttlSeconds, state, record.pairEpoch)
        sendControlAwait(controlId, json, 3_000L)
    }

    private suspend fun sendUnregisterBestEffort(
        linkId: String,
        reason: String,
    ): Boolean {
        if (client?.isOpen() != true) return false
        val controlId = RelayCrypto.randomToken(16)
        return sendControlAwait(controlId, RelayWire.unregisterControl(controlId, linkId, reason), 2_000L) is RelayIncoming.Ack
    }

    private suspend fun sendControlAwait(
        controlId: String,
        json: String,
        timeoutMs: Long,
    ): Any? {
        val deferred = CompletableDeferred<Any>()
        pendingControls[controlId] = deferred
        try {
            repeat(2) { attempt ->
                if (sendText(json) != true) return null
                val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
                if (result != null) return result
                if (attempt == 0) return@repeat
            }
            return null
        } finally {
            pendingControls.remove(controlId)
        }
    }

    private fun handleMessage(
        context: Context,
        text: String,
    ) {
        when (val incoming = RelayWire.parseIncoming(text)) {
            is RelayIncoming.Ping -> sendText(RelayWire.pong(incoming.id))
            is RelayIncoming.Pong -> lastInboundAt = System.currentTimeMillis()
            is RelayIncoming.Ack -> incoming.controlId?.let { pendingControls[it]?.complete(incoming) }
            is RelayIncoming.ControlError -> incoming.controlId?.let { pendingControls[it]?.complete(incoming) }
            is RelayIncoming.PairError, is RelayIncoming.LinkError -> Unit
            is RelayEnvelope -> scope.launch { handleEnvelope(context, incoming) }
            else -> Unit
        }
    }

    private fun startHeartbeat(
        context: Context,
        generation: Int,
    ) {
        heartbeatJob?.cancel()
        heartbeatJob =
            scope.launch {
                while (generation == clientGeneration && client?.isOpen() == true) {
                    delay(30_000L)
                    if (generation != clientGeneration) return@launch
                    sendText(RelayWire.ping(RelayCrypto.randomToken(16)))
                    if (System.currentTimeMillis() - lastInboundAt > 90_000L) {
                        VfsRelayDiagnostics.record("heartbeat_timeout")
                        client?.close(1001, "heartbeat")
                        return@launch
                    }
                }
            }
    }

    private fun lastInboundAgeMs(): Long =
        if (lastInboundAt > 0) System.currentTimeMillis() - lastInboundAt else -1L

    private fun onSocketGone(
        context: Context,
        code: Int?,
        reason: String,
    ) {
        if (manualClose) return
        val queued = client?.outboundQueued() ?: -1L
        heartbeatJob?.cancel()
        linkGate.clear()
        client = null
        VfsRelayDiagnostics.record(
            "socket_closed",
            code = code?.toString(),
            detail =
                "${reason.ifBlank { "Connection closed" }} " +
                    "last_inbound_ms=${lastInboundAgeMs()} queued=$queued",
        )
        if (code != null && RelayCloseCodes.isPermanent(code)) {
            VfsRelayDiagnostics.record("device_revoked", code = code.toString())
            serverStore?.update { it.copy(desiredConnected = false) }
            _state.value =
                VfsRelayState.Error(
                    "This device was revoked on the Relay Server.",
                    "Add a new device on the Relay Server and enter its Relay API Key.",
                )
            VfsSharingService.stop(context)
            return
        }
        val settings = serverStore?.load() ?: return
        if (!settings.desiredConnected) {
            VfsRelayDiagnostics.record("sharing_idle")
            _state.value = VfsRelayState.Idle
            VfsSharingService.stop(context)
            return
        }
        scheduleReconnect(context, reason.ifBlank { "Connection closed" })
    }

    private fun scheduleReconnect(
        context: Context,
        reason: String,
    ) {
        reconnectJob?.cancel()
        reconnectAttempt++
        val wait = RelayRuntimePolicy.backoffMs(reconnectAttempt)
        VfsRelayDiagnostics.record(
            "backoff",
            code = "attempt_$reconnectAttempt",
            detail = reason,
        )
        _state.value = VfsRelayState.Backoff(reason, System.currentTimeMillis() + wait)
        reconnectJob =
            scope.launch {
                delay(wait)
                if (!isAvailable()) return@launch
                if (!RelayRuntimePolicy.shouldReconnect(serverStore?.load()?.desiredConnected == true)) {
                    _state.value = VfsRelayState.Idle
                    return@launch
                }
                runCatching { connectInternal(context.applicationContext, auto = true) }
                    .onFailure { error ->
                        if (error is CancellationException) throw error
                        if (error is RelayProvisionException && !error.retryable) {
                            serverStore?.update { it.copy(desiredConnected = false) }
                            _state.value = VfsRelayState.Error(error.message ?: "Connection failed")
                            VfsSharingService.stop(context)
                        } else {
                            failOrRetry(context, error.message ?: "Reconnect failed")
                        }
                    }
            }
    }

    private fun failOrRetry(
        context: Context,
        message: String,
    ) {
        val settings = serverStore?.load()
        val retryable =
            !(message.contains("revoked", ignoreCase = true) ||
                message.contains("suspended", ignoreCase = true) ||
                message.contains("api key", ignoreCase = true))
        if (settings?.desiredConnected == true && retryable) {
            scheduleReconnect(context, message)
        } else {
            _state.value = VfsRelayState.Error(message)
            VfsSharingService.stop(context)
        }
    }

    private fun handleEnvelope(
        context: Context,
        envelope: RelayEnvelope,
    ) {
        val record = runCatching { repository().load() }.getOrNull()?.firstOrNull { it.linkId == envelope.linkId }
        if (record == null) {
            if (envelope.linkId in revokedLinkIds) {
                sendLinkError(envelope, RelayLinkErrorCode.SHARE_REVOKED, "share revoked")
            } else {
                sendLinkError(envelope, RelayLinkErrorCode.LINK_UNKNOWN, "link unknown")
            }
            return
        }
        if (record.revokedAt != null || envelope.linkId in revokedLinkIds) {
            sendLinkError(envelope, RelayLinkErrorCode.SHARE_REVOKED, "share revoked")
            return
        }
        if (record.stopped && envelope.op != "pair") {
            sendLinkError(envelope, RelayLinkErrorCode.SHARE_PAUSED, "sharing is stopped")
            return
        }
        scope.launch {
            if (envelope.op == "pair") {
                val lock = linkLocks.getOrPut(record.linkId) { Mutex() }
                lock.withLock {
                    val current = latestShare(record.shareId) ?: return@withLock
                    runCatching { handlePairRequest(context, current, envelope) }
                        .onFailure { error ->
                            if (error is CancellationException) throw error
                            sendLinkError(envelope, RelayLinkErrorCode.AUTH_FAILED, "auth failed")
                        }
                }
            } else {
                // Data requests only share short-lived concurrent state
                // (response cache, nonce cache, in-flight set).  A long get
                // takes the per-Link stream lease inside handleDataRequest, so
                // stat/list on the same Link no longer wait for the whole
                // transfer.
                val current = latestShare(record.shareId) ?: return@launch
                runCatching { handleDataRequest(context, current, envelope) }
                    .onFailure { error ->
                        if (error is CancellationException) throw error
                        sendLinkError(envelope, RelayLinkErrorCode.AUTH_FAILED, "auth failed")
                    }
            }
        }
    }

    private suspend fun handlePairRequest(
        context: Context,
        record: VfsShareRecord,
        envelope: RelayEnvelope,
    ) {
        val pairId = envelope.pairId ?: return
        pairRequests.incrementAndGet()
        val now = System.currentTimeMillis()
        purgeExpiredCaches(now)
        if (record.stopped) {
            sendPairError(envelope, RelayPairErrorCode.SHARE_PAUSED, "sharing is stopped")
            return
        }
        if (!RelayClock.isFresh(envelope.ts, now)) {
            sendPairError(envelope, RelayPairErrorCode.STALE_TS, "timestamp outside window", serverTs = now, skewMs = now - envelope.ts)
            return
        }
        val cacheKey = "${record.linkId}|$pairId|${envelope.reqId}|${envelope.clientNonce}"
        pairResponseCache[cacheKey]?.takeIf { it.expiresAt > now }?.let {
            sendText(it.json)
            return
        }
        when (record.pairState) {
            VfsShareRecord.PAIR_PAUSED -> {
                sendPairError(envelope, RelayPairErrorCode.SHARE_PAUSED, "sharing is paused")
                return
            }

            VfsShareRecord.PAIR_EXPIRED -> {
                sendPairError(envelope, RelayPairErrorCode.CODE_EXPIRED, "pairing code expired")
                return
            }

            VfsShareRecord.PAIR_CONSUMED -> {
                sendPairError(envelope, RelayPairErrorCode.CODE_CONSUMED, "pairing code already used")
                return
            }

            VfsShareRecord.PAIR_ACTIVE -> Unit
            else -> {
                sendPairError(envelope, RelayPairErrorCode.PAIR_UNKNOWN, "unknown pairing code")
                return
            }
        }
        if (record.pairId != pairId) {
            sendPairError(envelope, RelayPairErrorCode.PAIR_UNKNOWN, "unknown pairing code")
            return
        }
        val code = codes.get(record.shareId)
        if (code == null || code.pairId != pairId || code.isExpired(now)) {
            markPairExpired(record, pairId)
            sendPairError(envelope, RelayPairErrorCode.CODE_EXPIRED, "pairing code expired")
            return
        }
        val secret = shareStore!!.openSecret(record)
        val pairKey = RelayCrypto.pairKey(VfsPairing.ascii(code.code), envelope.linkIdRaw)
        val aad =
            RelayAad.pairRequest(
                envelope.linkIdRaw,
                RelayBase64.decodeUrl(pairId)!!,
                envelope.reqIdRaw,
                envelope.clientNonceRaw,
                envelope.ts,
                envelope.ivRaw,
            )
        val plaintext =
            runCatching { RelayCrypto.open(pairKey, envelope.ivRaw, envelope.ctRaw, aad) }
                .getOrElse {
                    rejectPairAttempt(envelope, record.linkId)
                    return
                }
        val parsed = RelayWire.parsePairPlaintext(plaintext)
        if (parsed == null || parsed.pairId != pairId || parsed.clientNonce != envelope.clientNonce) {
            rejectPairAttempt(envelope, record.linkId)
            return
        }
        pairLimiter.reset(record.linkId)
        val scopes = record.concreteScopes
        val responsePlaintext =
            RelayWire.pairResponsePlaintext(
                shareId = record.shareId,
                shareSecret = RelayBase64.encodeUrl(secret),
                scopes = RelayRoots.scopesSorted(scopes),
                roots = RelayRoots.of(scopes),
                label = record.label,
            )
        val responseKey = RelayCrypto.pairResponseKey(VfsPairing.ascii(code.code), envelope.clientNonceRaw)
        val responseTs = System.currentTimeMillis()
        val responseIv = RelayCrypto.randomBytes(RelayCrypto.IV_BYTES)
        val responseAad =
            RelayAad.pairResponse(
                envelope.linkIdRaw,
                pairId.let { RelayBase64.decodeUrl(it)!! },
                envelope.reqIdRaw,
                envelope.clientNonceRaw,
                requestTs = envelope.ts,
                requestIv = envelope.ivRaw,
                ts = responseTs,
                iv = responseIv,
            )
        val sealed = RelayCrypto.seal(responseKey, responsePlaintext, responseAad, responseIv)
        val responseJson =
            RelayWire.responseEnvelope(
                request = envelope,
                op = "pair",
                pairId = pairId,
                ts = responseTs,
                iv = RelayBase64.encodeUrl(sealed.iv),
                ct = RelayBase64.encodeUrl(sealed.ciphertext),
            )
        val consumed =
            repository().update(record.shareId) { current ->
                if (current.revokedAt != null ||
                    current.revokingAt != null ||
                    current.pairState != VfsShareRecord.PAIR_ACTIVE ||
                    current.pairId != pairId
                ) {
                    null
                } else {
                    current.nextPairState(
                        VfsShareRecord.PAIR_CONSUMED,
                        expiresAt = null,
                        pairedAt = System.currentTimeMillis(),
                    )
                }
            }
        if (consumed == null) {
            when (val latest = latestShare(record.shareId)) {
                null -> sendLinkError(envelope, RelayLinkErrorCode.SHARE_REVOKED, "share revoked")
                else ->
                    when {
                        latest.revokedAt != null || latest.revokingAt != null ->
                            sendLinkError(envelope, RelayLinkErrorCode.SHARE_REVOKED, "share revoked")

                        latest.pairState == VfsShareRecord.PAIR_PAUSED ->
                            sendPairError(envelope, RelayPairErrorCode.SHARE_PAUSED, "sharing is paused")

                        latest.pairState == VfsShareRecord.PAIR_EXPIRED ->
                            sendPairError(envelope, RelayPairErrorCode.CODE_EXPIRED, "pairing code expired")

                        latest.pairState == VfsShareRecord.PAIR_CONSUMED ->
                            sendPairError(envelope, RelayPairErrorCode.CODE_CONSUMED, "pairing code already used")

                        else ->
                            sendPairError(envelope, RelayPairErrorCode.PAIR_UNKNOWN, "unknown pairing code")
                    }
            }
            return
        }
        pairResponseCache[cacheKey] = CachedResponse(responseJson, code.expiresAt)
        codes.remove(record.shareId)
        VfsRelayDiagnostics.record("pair_consumed", linkId = consumed.linkId)
        sendText(responseJson)
        sendPairState(consumed)
        publishConnected()
    }

    private suspend fun handleDataRequest(
        context: Context,
        record: VfsShareRecord,
        envelope: RelayEnvelope,
    ) {
        dataRequests.incrementAndGet()
        val startedAt = System.nanoTime()
        val cacheKey = "${record.linkId}|${envelope.reqId}|${envelope.clientNonce}"
        val now = System.currentTimeMillis()
        purgeExpiredCaches(now)
        responseCache[cacheKey]?.takeIf { it.expiresAt > now }?.let {
            if (sendText(it.json)) publishConnected()
            return
        }
        if (!inFlight.add(cacheKey)) {
            dataError(record, RelayInnerError.IN_FLIGHT, "request is in flight")
            sendEncryptedInner(
                context,
                record,
                envelope,
                RelayWire.innerError(RelayInnerError.IN_FLIGHT, "request is in flight"),
                cache = false,
            )
            return
        }
        try {
            val secret = shareStore!!.openSecret(record)
            val shareKey = RelayCrypto.shareKey(secret, envelope.linkIdRaw)
            val requestKey = RelayCrypto.requestKey(shareKey, envelope.clientNonceRaw)
            val aad =
                RelayAad.request(
                    envelope.linkIdRaw,
                    envelope.reqIdRaw,
                    envelope.clientNonceRaw,
                    envelope.ts,
                    envelope.ivRaw,
                )
            val plaintext =
                runCatching { RelayCrypto.open(requestKey, envelope.ivRaw, envelope.ctRaw, aad) }
                    .getOrElse {
                        sendLinkError(envelope, RelayLinkErrorCode.AUTH_FAILED, "auth failed")
                        return
                    }
            val now = System.currentTimeMillis()
            if (!RelayClock.isFresh(envelope.ts, now)) {
                dataError(record, RelayInnerError.STALE_TS, "timestamp outside window")
                sendEncryptedInner(
                    context,
                    record,
                    envelope,
                    RelayWire.innerError(RelayInnerError.STALE_TS, "timestamp outside window"),
                )
                return
            }
            if (!nonces.remember(record.linkId, envelope.clientNonce)) {
                dataError(record, RelayInnerError.NONCE_REUSED, "nonce reused")
                sendEncryptedInner(
                    context,
                    record,
                    envelope,
                    RelayWire.innerError(RelayInnerError.NONCE_REUSED, "nonce reused"),
                )
                return
            }
            val inner =
                runCatching { RelayWire.parseInnerRequest(plaintext) }
                    .getOrElse { error ->
                        val code = (error as? RelayProtocolException)?.code ?: RelayInnerError.BAD_REQUEST
                        dataError(record, code, error.message ?: "bad request")
                        sendEncryptedInner(context, record, envelope, RelayWire.innerError(code, error.message ?: "bad request"))
                        return
                    }
            val source = sourceFor(context, record, secret)
            if (inner is RelayInnerRequest.Read && inner.stream) {
                val streamLock = streamLocks.getOrPut(record.linkId) { Mutex() }
                streamLock.withLock {
                    streamRead(record, envelope, source, shareKey, inner)
                }
                return
            }
            val response =
                runCatching { dispatch(source, inner) }
                    .getOrElse { error ->
                        val code =
                            when (error) {
                                is RelaySourceException -> error.code
                                is io.nekohasekai.sfa.vfs.VfsException -> error.code
                                else -> RelayInnerError.PROVIDER_ERROR
                            }
                        dataError(
                            record,
                            code,
                            error.message ?: "provider error",
                            when (inner) {
                                is RelayInnerRequest.Stat -> inner.path
                                is RelayInnerRequest.List -> inner.path
                                is RelayInnerRequest.Read -> inner.path
                            },
                        )
                        RelayDispatch(RelayWire.innerError(code, error.message ?: "provider error"), 0, cache = false)
                    }
            sendEncryptedInner(context, record, envelope, response.payload, shareKey, cache = response.cache)
            recordSlowRequest(
                record,
                when (inner) {
                    is RelayInnerRequest.Stat -> inner.path
                    is RelayInnerRequest.List -> inner.path
                    is RelayInnerRequest.Read -> inner.path
                },
                startedAt,
                response.payload.size.toLong(),
            )
            recordLastUsed(record.shareId)
        } finally {
            inFlight.remove(cacheKey)
        }
    }

    private suspend fun dispatch(
        source: VfsRelaySource,
        request: RelayInnerRequest,
    ): RelayDispatch =
        when (request) {
            is RelayInnerRequest.Stat -> RelayDispatch(RelayWire.statResponse(source.stat(request.path)), 0)
            is RelayInnerRequest.List -> {
                val page = source.list(request.path, request.cursor, request.limit)
                RelayDispatch(RelayWire.listResponse(page.entries, page.nextCursor), 0)
            }

            is RelayInnerRequest.Read -> {
                val result = source.read(request.path, request.offset, request.length, request.etag)
                RelayDispatch(
                    RelayWire.readResponse(result.data, result.etag, result.offset, result.nextOffset, result.eof),
                    result.data.size,
                )
            }
        }

    private fun sourceFor(
        context: Context,
        record: VfsShareRecord,
        secret: ByteArray,
    ): VfsRelaySource =
        sourceCache.getOrPut(record.shareId) {
            val count = repository().load().count { it.revokedAt == null }
            AndroidRelaySources.create(
                context = context,
                share = record,
                secret = secret,
                shareCount = count,
                deviceId = record.deviceId,
            )
        }

    private fun sendEncryptedInner(
        context: Context,
        record: VfsShareRecord,
        envelope: RelayEnvelope,
        inner: ByteArray,
        shareKey: ByteArray? = null,
        cache: Boolean = true,
    ) {
        if (client?.isOpen() != true) return
        val latest = latestShare(record.shareId) ?: return
        if (!RelayRuntimePolicy.responseAllowed(latest, revokedLinkIds)) return
        val key =
            shareKey ?: run {
                val secret = runCatching { shareStore!!.openSecret(record) }.getOrNull() ?: return
                RelayCrypto.shareKey(secret, envelope.linkIdRaw)
            }
        val responseKey = RelayCrypto.responseKey(key, envelope.clientNonceRaw)
        val ts = System.currentTimeMillis()
        val iv = RelayCrypto.randomBytes(RelayCrypto.IV_BYTES)
        val aad =
            RelayAad.response(
                envelope.linkIdRaw,
                envelope.reqIdRaw,
                envelope.clientNonceRaw,
                requestTs = envelope.ts,
                requestIv = envelope.ivRaw,
                ts = ts,
                iv = iv,
            )
        val sealed = RelayCrypto.seal(responseKey, inner, aad, iv)
        val text =
            RelayWire.responseEnvelope(
                request = envelope,
                op = "vfs",
                pairId = null,
                ts = ts,
                iv = RelayBase64.encodeUrl(sealed.iv),
                ct = RelayBase64.encodeUrl(sealed.ciphertext),
            )
        if (cache) {
            responseCache["${record.linkId}|${envelope.reqId}|${envelope.clientNonce}"] =
                CachedResponse(text, System.currentTimeMillis() + RESPONSE_CACHE_MS)
        }
        if (sendText(text)) publishConnected()
    }

    private fun rejectPairAttempt(
        envelope: RelayEnvelope,
        linkId: String,
    ) {
        if (pairLimiter.allow(linkId)) {
            sendPairError(envelope, RelayPairErrorCode.CODE_INVALID, "pairing code is invalid")
        } else {
            sendPairError(
                envelope,
                RelayPairErrorCode.RATE_LIMITED,
                "too many pairing attempts",
                retryAfterMs = pairLimiter.retryAfterMs(),
            )
        }
    }

    private fun sendPairError(
        envelope: RelayEnvelope,
        code: String,
        message: String,
        retryAfterMs: Long? = null,
        serverTs: Long? = null,
        skewMs: Long? = null,
    ) {
        pairErrors.incrementAndGet()
        VfsRelayDiagnostics.record(
            "pair_error",
            linkId = envelope.linkId,
            code = code,
            detail = message,
        )
        sendText(
            RelayWire.pairError(
                consumerId = envelope.consumerId,
                linkId = envelope.linkId,
                pairId = envelope.pairId ?: return,
                reqId = envelope.reqId,
                code = code,
                message = message,
                retryAfterMs = retryAfterMs,
                serverTs = serverTs,
                skewMs = skewMs,
            ),
        )
    }

    private fun purgeExpiredCaches(now: Long) {
        if (responseCache.size > 512) {
            responseCache.entries.removeIf { it.value.expiresAt <= now }
        }
        if (pairResponseCache.size > 64) {
            pairResponseCache.entries.removeIf { it.value.expiresAt <= now }
        }
    }

    private fun sendLinkError(
        envelope: RelayEnvelope,
        code: String,
        message: String,
    ) {
        dataErrors.incrementAndGet()
        VfsRelayDiagnostics.record(
            "link_error",
            linkId = envelope.linkId,
            code = code,
            detail = message,
        )
        sendText(RelayWire.linkError(envelope.consumerId, envelope.linkId, envelope.reqId, code, message))
    }

    /**
     * Records a non-stream request over 5s. Streamed reads are excluded:
     * their elapsed time tracks bytes, so a healthy large get exceeds the
     * threshold by design; aborts are recorded by [streamRead].
     */
    private fun recordSlowRequest(
        record: VfsShareRecord,
        path: String,
        startedAt: Long,
        bytes: Long,
    ) {
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        if (elapsedMs < 5_000) return
        VfsRelayDiagnostics.record(
            "request_slow",
            linkId = record.linkId,
            path = path,
            detail = "elapsed_ms=$elapsedMs bytes=$bytes",
        )
    }

    /**
     * One `get`. Holds the last plaintext chunk so a changed file becomes an
     * error frame instead of a last data frame. Two chunks may sit in the
     * WebSocket queue so the next chunk is sealed while the previous one is
     * written. A heartbeat still shares that queue.
     */
    private suspend fun streamRead(
        record: VfsShareRecord,
        envelope: RelayEnvelope,
        source: VfsRelaySource,
        shareKey: ByteArray,
        inner: RelayInnerRequest.Read,
    ) {
        val consumerRaw = RelayBase64.decodeUrl(envelope.consumerId)
        if (consumerRaw == null || consumerRaw.size != 16) {
            dataError(record, RelayInnerError.BAD_REQUEST, "bad consumer id", inner.path)
            return
        }
        val responseKey = RelayCrypto.responseKey(shareKey, envelope.clientNonceRaw)
        var seq = 0
        var held: ByteArray? = null
        var plainBytes = 0L
        try {
            source.transfer(
                inner.path,
                inner.offset,
                inner.streamLength,
                inner.etag,
                RelayWire.STREAM_CHUNK_BYTES,
            ) { chunk ->
                if (chunk.isEmpty()) return@transfer
                val prev = held
                if (prev != null) {
                    sendStreamChunk(envelope, consumerRaw, responseKey, prev, seq, last = false, error = false)
                    plainBytes += prev.size
                    seq++
                }
                held = chunk
            }
            val last = held
            if (last != null) {
                sendStreamChunk(envelope, consumerRaw, responseKey, last, seq, last = true, error = false)
                plainBytes += last.size
            } else {
                sendStreamChunk(envelope, consumerRaw, responseKey, ByteArray(0), seq, last = true, error = false)
            }
        } catch (_: RelayStreamSendFailed) {
            VfsRelayDiagnostics.record(
                "stream_aborted",
                linkId = record.linkId,
                path = inner.path,
                detail =
                    "bytes=$plainBytes seq=$seq last_inbound_ms=${lastInboundAgeMs()} " +
                        "queued=${client?.outboundQueued() ?: -1L}",
            )
            return
        } catch (error: CancellationException) {
            throw error
        } catch (error: RelaySourceException) {
            val message = error.message ?: "provider error"
            dataError(record, error.code, message, inner.path)
            sendStreamError(envelope, consumerRaw, responseKey, error.code, message, seq)
        } catch (error: Exception) {
            val message = error.message ?: "provider error"
            dataError(record, RelayInnerError.PROVIDER_ERROR, message, inner.path)
            sendStreamError(envelope, consumerRaw, responseKey, RelayInnerError.PROVIDER_ERROR, message, seq)
        }
        // Streams are byte-bound; their health is visible through
        // stream_aborted/socket_closed and the CLI wall time, so they do not
        // feed the control-request request_slow metric.
        recordLastUsed(record.shareId)
    }

    private suspend fun sendStreamError(
        envelope: RelayEnvelope,
        consumerRaw: ByteArray,
        responseKey: ByteArray,
        code: String,
        message: String,
        sequence: Int,
    ) {
        try {
            sendStreamChunk(
                envelope,
                consumerRaw,
                responseKey,
                RelayWire.innerError(code, message),
                sequence,
                last = true,
                error = true,
            )
        } catch (_: RelayStreamSendFailed) {
        }
    }

    private suspend fun sendStreamChunk(
        envelope: RelayEnvelope,
        consumerRaw: ByteArray,
        responseKey: ByteArray,
        plain: ByteArray,
        sequence: Int,
        last: Boolean,
        error: Boolean,
    ) {
        val iv = RelayCrypto.randomBytes(RelayCrypto.IV_BYTES)
        val aad =
            RelayAad.stream(
                envelope.linkIdRaw,
                envelope.reqIdRaw,
                envelope.clientNonceRaw,
                envelope.ts,
                envelope.ivRaw,
                iv,
                sequence,
            )
        val sealed = RelayCrypto.seal(responseKey, plain, aad, iv)
        val frame =
            RelayWire.streamFrame(
                consumerId = consumerRaw,
                linkId = envelope.linkIdRaw,
                reqId = envelope.reqIdRaw,
                iv = iv,
                sequence = sequence,
                last = last,
                error = error,
                ciphertext = sealed.ciphertext,
            )
        while (client?.isOpen() == true && (client?.outboundQueued() ?: 0L) > STREAM_SEND_QUEUE) {
            delay(1)
        }
        if (client?.isOpen() != true) throw RelayStreamSendFailed()
        if (!sendBinary(frame)) throw RelayStreamSendFailed()
        yield()
    }

    private fun dataError(
        record: VfsShareRecord,
        code: String,
        message: String,
        path: String? = null,
    ) {
        dataErrors.incrementAndGet()
        VfsRelayDiagnostics.record(
            "request_error",
            linkId = record.linkId,
            code = code,
            detail = message,
            path = path,
        )
    }

    suspend fun createShare(
        context: Context,
        label: String,
        scopes: Set<RelayScope>,
        selectedUris: List<String> = emptyList(),
    ): Result<VfsShareRecord> = withContext(Dispatchers.IO) {
        createShareResult(context, label, scopes, selectedUris)
    }

    private suspend fun createShareResult(
        context: Context,
        label: String,
        scopes: Set<RelayScope>,
        selectedUris: List<String>,
    ): Result<VfsShareRecord> =
        runCatching {
            ensure(context)
            checkStore()
            val settings = serverStore!!.load()
            val server =
                settings.selectedServer()
                    ?: throw RelayProvisionException("NO_SERVER", "Select a Relay Server first.", false)
            val account =
                settings.accounts.firstOrNull {
                    it.serverId == server.id && it.canonicalBase == server.baseUrl
                }
            val existing = repository().load().filter { it.revokedAt == null && it.registrationState != VfsShareRecord.STATE_FAILED }
            if (existing.count { it.serverId == server.id && it.canonicalBase == server.baseUrl } >= MAX_SHARES) {
                throw RelayProvisionException("SHARE_LIMIT", "This Relay Server already has 8 Links. Revoke one first.", false)
            }
            if (scopes.isEmpty()) throw RelayProvisionException("EMPTY_SCOPE", "Choose at least one scope.", false)
            val cleanLabel = sanitizeLabel(label)
            val linkId = RelayCrypto.randomToken(16)
            val shareId = RelayCrypto.randomToken(16)
            val secret = RelayCrypto.randomBytes(32)
            val created =
                shareStore!!.newRecord(
                    shareId = shareId,
                    label = cleanLabel,
                    linkId = linkId,
                    secret = secret,
                    scopes = scopes,
                    serverId = server.id,
                    relayId = account?.relayId.orEmpty(),
                    canonicalBase = server.baseUrl,
                    deviceId = account?.deviceId.orEmpty(),
                    selectedUris = selectedUris,
                )
            secret.fill(0)
            repository().add(created)
            VfsRelayDiagnostics.record("link_created", linkId = created.linkId)
            publishShares()
            scheduleActivation(context.applicationContext, shareId)
            created
        }

    private fun scheduleActivation(
        context: Context,
        shareId: String,
    ) {
        activationJobs.compute(shareId) { _, existing ->
            if (existing?.isActive == true) return@compute existing
            scope.launch {
                try {
                    activateShare(context, shareId)
                } finally {
                    activationJobs.remove(shareId)
                }
            }
        }
    }

    /** Completes the network half of Create after the local Link is already visible. */
    suspend fun activateShare(
        context: Context,
        shareId: String,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensure(context)
                checkStore()
                val record =
                    latestShare(shareId)
                        ?: throw RelayProvisionException("SHARE_NOT_FOUND", "This Link no longer exists.", false)
                if (record.revokedAt != null) return@runCatching
                if (record.registrationState == VfsShareRecord.STATE_REGISTERED) return@runCatching
                if (_state.value is VfsRelayState.Connected) {
                    registerAll(context, clientGeneration)
                } else if (client?.isOpen() != true) {
                    syncServing(context).getOrThrow()
                }
                awaitRegistration(shareId)
                Unit
            }.onFailure { error ->
                if (error is CancellationException) throw error
                val message = error.message ?: "Could not register this Link."
                repository().update(shareId) { record ->
                    if (record.revokedAt != null) null else record.copy(lastError = message)
                }
                publishShares()
            }
        }

    private suspend fun awaitRegistration(
        shareId: String,
        timeoutMs: Long = 15_000L,
    ): VfsShareRecord {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val record =
                latestShare(shareId)
                    ?: throw RelayProvisionException("SHARE_NOT_FOUND", "This Link no longer exists.", false)
            if (record.revokedAt != null) {
                throw RelayProvisionException("SHARE_REVOKED", "This Link was revoked.", false)
            }
            when (record.registrationState) {
                VfsShareRecord.STATE_REGISTERED -> return record
                VfsShareRecord.STATE_FAILED ->
                    throw RelayProvisionException(
                        "SHARE_REGISTRATION_FAILED",
                        record.lastError ?: "The Relay Server rejected this Link.",
                        false,
                    )
            }
            if (System.currentTimeMillis() >= deadline) {
                throw RelayProvisionException(
                    "SHARE_NOT_REGISTERED",
                    "This Link is still registering. Try again in a moment.",
                    true,
                )
            }
            delay(100L)
        }
    }

    suspend fun newCode(
        context: Context,
        shareId: String,
    ): Result<VfsPairingUi> = withContext(Dispatchers.IO) { newCodeResult(context, shareId) }

    private suspend fun newCodeResult(
        context: Context,
        shareId: String,
    ): Result<VfsPairingUi> =
        runCatching {
            ensure(context)
            checkStore()
            val existing =
                latestShare(shareId)
                    ?: throw RelayProvisionException("SHARE_NOT_FOUND", "This Link no longer exists.", false)
            if (existing.revokedAt != null) throw RelayProvisionException("SHARE_REVOKED", "This Link was revoked.", false)
            if (existing.stopped) {
                repository().update(shareId) { current ->
                    if (current.revokedAt != null) {
                        null
                    } else {
                        current.copy(stopped = false, lastError = null)
                    }
                }
                publishShares()
            }
            if (client?.isOpen() != true) {
                syncServing(context).getOrThrow()
            }
            if (client?.isOpen() != true) {
                throw RelayProvisionException("NOT_CONNECTED", "VFS could not reach the Relay Server.", false)
            }
            val record = latestShare(shareId)
                ?: throw RelayProvisionException("SHARE_NOT_FOUND", "This Link no longer exists.", false)
            if (record.revokedAt != null) throw RelayProvisionException("SHARE_REVOKED", "This Link was revoked.", false)
            val ready =
                if (record.registrationState == VfsShareRecord.STATE_REGISTERED) {
                    record
                } else {
                    awaitRegistration(shareId)
                }
            val settings = serverStore!!.load()
            val server =
                settings.selectedServer()
                    ?: throw RelayProvisionException("NO_SERVER", "Select a Relay Server first.", false)
            if (ready.serverId != server.id || ready.canonicalBase != server.baseUrl) {
                throw RelayProvisionException(
                    "SHARE_OFFLINE",
                    "This Link belongs to another Relay Server. Switch to that Relay Server first.",
                    false,
                )
            }
            if (ready.registrationState != VfsShareRecord.STATE_REGISTERED ||
                !linkGate.canSendPair(ready.linkId)
            ) {
                throw RelayProvisionException("SHARE_NOT_REGISTERED", "This Link is not registered with the Relay Server. Reconnect and try again.", true)
            }
            val now = System.currentTimeMillis()
            pairResponseCache.keys.removeIf { it.startsWith("${ready.linkId}|") }
            val code = VfsPairing.generate()
            val pairId = VfsPairing.pairId(ready.linkId, code)
            val expiresAt = now + VfsPairing.TTL_MS
            val activated =
                repository().update(shareId) { current ->
                    if (current.revokedAt != null ||
                        current.revokingAt != null ||
                        current.serverId != server.id ||
                        current.canonicalBase != server.baseUrl ||
                        current.registrationState != VfsShareRecord.STATE_REGISTERED
                    ) {
                        null
                    } else {
                        current.nextPairState(
                            VfsShareRecord.PAIR_ACTIVE,
                            pairId = pairId,
                            expiresAt = expiresAt,
                        )
                    }
                } ?: throw RelayProvisionException(
                    "SHARE_CHANGED",
                    "This Link changed or was revoked. Reconnect and try again.",
                    true,
                )
            codes.put(VfsPairingCode(shareId, pairId, code, now, expiresAt))
            val ack = sendPairControlAwait(activated, pairId, PAIR_TTL_SECONDS, "active")
            if (ack !is RelayIncoming.Ack) {
                codes.remove(shareId)
                repository().update(shareId) { current ->
                    if (current.pairId == pairId && current.pairState == VfsShareRecord.PAIR_ACTIVE) {
                        current.nextPairState(VfsShareRecord.PAIR_EXPIRED, expiresAt = null)
                    } else {
                        current
                    }
                }
                publishConnected()
                VfsRelayDiagnostics.record(
                    "pair_code_failed",
                    linkId = activated.linkId,
                    code = "PAIR_NOT_ACKED",
                )
                throw RelayProvisionException(
                    "PAIR_NOT_ACKED",
                    "The Relay Server did not confirm the Pairing Code. Try again.",
                    true,
                )
            }
            schedulePairExpiry(shareId, pairId, expiresAt)
            publishConnected()
            val ui =
                pairingUi(shareId)
                    ?: throw RelayProvisionException("PAIR_NOT_READY", "Could not prepare the Pairing Code.", true)
            VfsRelayDiagnostics.record("pair_code_created", linkId = ready.linkId)
            ui
        }

    suspend fun refillPairing(
        context: Context,
        shareId: String,
    ): Result<VfsPairingUi> = withContext(Dispatchers.IO) { refillPairingResult(context, shareId) }

    private suspend fun refillPairingResult(
        context: Context,
        shareId: String,
    ): Result<VfsPairingUi> =
        runCatching {
            ensure(context)
            checkStore()
            if (client?.isOpen() != true) {
                syncServing(context).getOrThrow()
            }
            val record =
                latestShare(shareId)
                    ?: throw RelayProvisionException("SHARE_NOT_FOUND", "This Link no longer exists.", false)
            if (record.revokedAt != null) throw RelayProvisionException("SHARE_REVOKED", "This Link was revoked.", false)
            if (record.stopped) throw RelayProvisionException("SHARE_PAUSED", "This Link is stopped.", false)
            val current = codes.get(shareId)
                ?: throw RelayProvisionException("PAIR_NOT_READY", "This code is no longer active.", false)
            if (current.isExpired(System.currentTimeMillis()) || record.pairId != current.pairId || record.pairState != VfsShareRecord.PAIR_ACTIVE) {
                throw RelayProvisionException("PAIR_NOT_READY", "This code is no longer active.", false)
            }
            val now = System.currentTimeMillis()
            val expiresAt = now + VfsPairing.TTL_MS
            val extended =
                repository().update(shareId) { latest ->
                    if (latest.revokedAt != null ||
                        latest.pairState != VfsShareRecord.PAIR_ACTIVE ||
                        latest.pairId != current.pairId
                    ) {
                        null
                    } else {
                        latest.nextPairState(
                            VfsShareRecord.PAIR_ACTIVE,
                            pairId = current.pairId,
                            expiresAt = expiresAt,
                        )
                    }
                } ?: throw RelayProvisionException("SHARE_CHANGED", "This Link changed. Try again.", true)
            val ack = sendPairControlAwait(extended, current.pairId, PAIR_TTL_SECONDS, "active")
            if (ack !is RelayIncoming.Ack) {
                repository().update(shareId) { latest ->
                    if (latest.pairId == current.pairId && latest.pairState == VfsShareRecord.PAIR_ACTIVE) {
                        latest.copy(pairExpiresAt = record.pairExpiresAt)
                    } else {
                        latest
                    }
                }
                publishConnected()
                throw RelayProvisionException("PAIR_NOT_ACKED", "The Relay Server did not confirm the new timer.", true)
            }
            codes.extend(shareId, expiresAt)
            schedulePairExpiry(shareId, current.pairId, expiresAt)
            publishConnected()
            val ui =
                pairingUi(shareId)
                    ?: throw RelayProvisionException("PAIR_NOT_READY", "Could not refill the Pairing Code.", true)
            VfsRelayDiagnostics.record("pair_code_refilled", linkId = record.linkId)
            ui
        }

    private suspend fun sendPairControlAwait(
        record: VfsShareRecord,
        pairId: String,
        ttlSeconds: Long,
        state: String,
    ): Any? {
        val controlId = RelayCrypto.randomToken(16)
        val json = RelayWire.pairControl(controlId, record.linkId, pairId, ttlSeconds, state, record.pairEpoch)
        return sendControlAwait(controlId, json, CONTROL_TIMEOUT_MS)
    }

    private fun schedulePairExpiry(
        shareId: String,
        pairId: String,
        expiresAt: Long,
    ) {
        expiryJobs.remove(shareId)?.cancel()
        expiryJobs[shareId] =
            scope.launch {
                delay((expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
                val expired =
                    repository().update(shareId) { current ->
                        if (current.pairId == pairId && current.pairState == VfsShareRecord.PAIR_ACTIVE) {
                            current.nextPairState(VfsShareRecord.PAIR_EXPIRED, expiresAt = null)
                        } else {
                            null
                        }
                    } ?: return@launch
                codes.remove(shareId)
                VfsRelayDiagnostics.record("pair_expired", linkId = expired.linkId)
                sendPairState(expired)
                publishConnected()
            }
    }

    fun pairingUi(shareId: String): VfsPairingUi? {
        val record = latestShare(shareId) ?: return null
        val code = codes.get(shareId) ?: return null
        if (record.pairState != VfsShareRecord.PAIR_ACTIVE) return null
        if (code.isExpired(System.currentTimeMillis())) return null
        val text = VfsPairing.ascii(code.code)
        return VfsPairingUi(
            shareId = shareId,
            linkId = record.linkId,
            code = text,
            expiresAt = code.expiresAt,
        )
    }

    fun isDesiredConnected(context: Context): Boolean {
        ensure(context)
        return serverStore?.load()?.desiredConnected == true
    }

    /**
     * Add or remove picked files on an existing Link. The Share Key and pairing
     * code stay. The next `list /selected` sees the new set.
     */
    suspend fun setSelectedUris(
        context: Context,
        shareId: String,
        uris: List<String>,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensure(context)
                checkStore()
                val current =
                    latestShare(shareId)
                        ?: throw RelayProvisionException("SHARE_NOT_FOUND", "This Link no longer exists.", false)
                if (current.revokedAt != null || current.revokingAt != null) {
                    throw RelayProvisionException("SHARE_REVOKED", "This Link was revoked.", false)
                }
                val updated =
                    repository().update(shareId) { record ->
                        if (record.revokedAt != null || record.revokingAt != null) {
                            null
                        } else {
                            record.withSelectedUris(uris)
                        }
                    } ?: throw RelayProvisionException("SHARE_CHANGED", "This Link changed. Try again.", true)
                sourceCache.remove(shareId)
                releaseDroppedUriPermissions(context, current.selectedUris, updated.selectedUris)
                publishShares()
            }
        }

    /**
     * Stop sharing from the notification. Current Links stay on disk with
     * their keys, reads are refused, and the provider socket closes. Process
     * start leaves it stopped. Show pairing line resumes that one Link.
     */
    suspend fun stopSharing(context: Context): Result<Unit> =
        withContext(Dispatchers.IO) { stopSharingResult(context) }

    /**
     * Temporarily stop or resume one Link. The Link and its key stay on disk;
     * data and pair requests get LINK_PAUSED until it is started again.
     */
    suspend fun setShareStopped(
        context: Context,
        shareId: String,
        stopped: Boolean,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensure(context)
                checkStore()
                val current =
                    latestShare(shareId)
                        ?: throw RelayProvisionException("SHARE_NOT_FOUND", "This Link no longer exists.", false)
                if (current.revokedAt != null || current.revokingAt != null) {
                    throw RelayProvisionException("SHARE_REVOKED", "This Link was revoked.", false)
                }
                if (stopped) {
                    codes.remove(shareId)
                    expiryJobs.remove(shareId)?.cancel()
                    responseCache.keys.removeIf { it.startsWith("${current.linkId}|") }
                    pairResponseCache.keys.removeIf { it.startsWith("${current.linkId}|") }
                }
                val updated =
                    repository().update(shareId) { record ->
                        if (record.revokedAt != null || record.revokingAt != null) {
                            null
                        } else {
                            val paused =
                                if (stopped && record.pairState == VfsShareRecord.PAIR_ACTIVE) {
                                    record.nextPairState(VfsShareRecord.PAIR_EXPIRED, expiresAt = null)
                                } else {
                                    record
                                }
                            paused.copy(
                                stopped = stopped,
                                lastError = if (stopped) paused.lastError else null,
                            )
                        }
                    } ?: throw RelayProvisionException("SHARE_CHANGED", "This Link changed. Try again.", true)
                VfsRelayDiagnostics.record(
                    if (stopped) "link_stopped" else "link_resumed",
                    linkId = updated.linkId,
                )
                publishShares()
                if (!stopped && client?.isOpen() != true) {
                    syncServing(context).getOrThrow()
                }
                publishConnected()
                updated
                Unit
            }
        }

    private suspend fun stopSharingResult(context: Context): Result<Unit> =
        runCatching {
            ensure(context)
            checkStore()
            reconnectJob?.cancel()
            val settings = serverStore!!.update { it.copy(desiredConnected = false) }
            val server = settings.selectedServer()
            val records =
                if (server == null) {
                    emptyList()
                } else {
                    repository().load().filter {
                        it.serverId == server.id &&
                            it.canonicalBase == server.baseUrl &&
                            it.revokedAt == null
                    }
                }
            for (record in records) {
                val paused =
                    repository().update(record.shareId) { current ->
                        if (current.revokedAt != null || current.revokingAt != null) {
                            null
                        } else {
                            current
                                .copy(stopped = true)
                                .nextPairState(
                                    VfsShareRecord.PAIR_PAUSED,
                                    expiresAt = null,
                                )
                        }
                    } ?: continue
                codes.remove(record.shareId)
                if (client?.isOpen() == true && paused.registrationState == VfsShareRecord.STATE_REGISTERED) {
                    sendPairControl(paused, null, null, "paused")
                }
            }
            manualClose = true
            heartbeatJob?.cancel()
            trafficJob?.cancel()
            linkGate.clear()
            responseCache.clear()
            pairResponseCache.clear()
            client?.close(1000, "stop sharing")
            client = null
            VfsRelayDiagnostics.record("sharing_stopped")
            _state.value = VfsRelayState.Idle
            VfsSharingService.stop(context)
            publishShares()
        }

    suspend fun disconnect(context: Context): Result<Unit> =
        withContext(Dispatchers.IO) { disconnectResult(context) }

    private suspend fun disconnectResult(context: Context): Result<Unit> =
        runCatching {
            ensure(context)
            checkStore()
            reconnectJob?.cancel()
            val settings = serverStore!!.update { it.copy(desiredConnected = false) }
            val server = settings.selectedServer()
            val records =
                if (server == null) {
                    emptyList()
                } else {
                    repository().load().filter {
                        it.serverId == server.id &&
                            it.canonicalBase == server.baseUrl &&
                            it.revokedAt == null &&
                            it.registrationState == VfsShareRecord.STATE_REGISTERED
                    }
                }
            for (record in records) {
                repository().update(record.shareId) { current ->
                    if (current.revokedAt != null || current.revokingAt != null) {
                        null
                    } else {
                        current.nextPairState(VfsShareRecord.PAIR_PAUSED, expiresAt = null)
                    }
                }
                codes.remove(record.shareId)
                sendUnregisterBestEffort(record.linkId, "shutdown")
            }
            manualClose = true
            heartbeatJob?.cancel()
            linkGate.clear()
            client?.close(1000, "disconnect")
            client = null
            VfsRelayDiagnostics.record("sharing_disconnected")
            _state.value = VfsRelayState.Idle
            VfsSharingService.stop(context)
            publishShares()
        }

    suspend fun revokeShare(
        context: Context,
        shareId: String,
    ): Result<Unit> = withContext(Dispatchers.IO) { revokeShareResult(context, shareId) }

    private suspend fun revokeShareResult(
        context: Context,
        shareId: String,
    ): Result<Unit> =
        runCatching {
            ensure(context)
            checkStore()
            val record = latestShare(shareId)
                ?: throw RelayProvisionException("SHARE_NOT_FOUND", "This Link no longer exists.", false)
            val revoked =
                repository().update(shareId) { current ->
                    if (current.revokedAt != null || current.revokingAt != null) {
                        current
                    } else {
                        current.copy(
                            revokedAt = System.currentTimeMillis(),
                            revokingAt = System.currentTimeMillis(),
                            pairState = VfsShareRecord.PAIR_PAUSED,
                            pairEpoch = current.pairEpoch + 1,
                            // The Share Key is gone locally even if the tombstone
                            // notification has to be retried on the next Connect.
                            secretCiphertext = "",
                            lastError = null,
                        )
                    }
                } ?: throw RelayProvisionException("SHARE_NOT_FOUND", "This Link no longer exists.", false)
            VfsRelayDiagnostics.record("link_revoked", linkId = revoked.linkId)
            codes.remove(shareId)
            expiryJobs.remove(shareId)?.cancel()
            revokedLinkIds.add(revoked.linkId)
            linkGate.forget(revoked.linkId)
            responseCache.keys.removeIf { it.startsWith("${revoked.linkId}|") }
            pairResponseCache.keys.removeIf { it.startsWith("${revoked.linkId}|") }
            val settings = serverStore!!.load()
            val selected = settings.selectedServer()
            val owningServer =
                selected != null &&
                    revoked.serverId == selected.id &&
                    revoked.canonicalBase == selected.baseUrl
            // v1 has no cross-server pending Revoke: an offline Share owned by
            // another Relay Server is deleted locally; reconnect to that server
            // to tombstone it remotely.
            val tombstoned = !owningServer || sendUnregisterBestEffort(revoked.linkId, "revoked")
            if (tombstoned) {
                removeShare(shareId)
            }
            val remaining =
                if (selected == null) {
                    emptyList()
                } else {
                    RelayRuntimePolicy.currentServerActiveShares(
                        repository().load(),
                        selected.id,
                        selected.baseUrl,
                    )
                }
            if (remaining.isEmpty() && tombstoned) {
                reconnectJob?.cancel()
                serverStore!!.update { it.copy(desiredConnected = false) }
                manualClose = true
                heartbeatJob?.cancel()
                client?.close(1000, "no shares")
                client = null
                _state.value = VfsRelayState.Idle
                VfsSharingService.stop(context)
            } else if (remaining.isEmpty()) {
                // The last current-server Share is revoked but the tombstone
                // is still pending; close the empty session and retry later.
                manualClose = true
                client?.close(1000, "revoke pending")
                client = null
                manualClose = false
                scheduleReconnect(context, "Revoke still needs the Relay Server")
            } else if (RelayRuntimePolicy.shouldRescheduleAfterRevoke(
                    remaining = remaining.size,
                    tombstoned = tombstoned,
                    desiredConnected = serverStore!!.load().desiredConnected,
                    clientOpen = client?.isOpen() == true,
                )
            ) {
                scheduleReconnect(context, "Revoke still needs the Relay Server")
            }
            publishConnected()
        }

    private suspend fun stopEmptySession(context: Context) {
        val settings = serverStore?.load() ?: return
        val server = settings.selectedServer() ?: return
        stopIfNoCurrentServerShares(context, server.id, server.baseUrl)
    }

    /** After a revoked-link cleanup, never keep an empty "Connected" session.
     * Pending tombstone records stay on disk for the next Connect retry.
     */
    private suspend fun stopIfNoCurrentServerShares(
        context: Context,
        serverId: String,
        canonicalBase: String,
    ): Boolean {
        val remaining =
            RelayRuntimePolicy.currentServerActiveShares(
                repository().load(),
                serverId,
                canonicalBase,
            )
        if (!RelayRuntimePolicy.shouldStopEmptySession(remaining.size)) return false
        VfsRelayDiagnostics.record("session_stopped")
        reconnectJob?.cancel()
        serverStore?.update { it.copy(desiredConnected = false) }
        manualClose = true
        heartbeatJob?.cancel()
        linkGate.clear()
        client?.close(1000, "no shares")
        client = null
        _state.value = VfsRelayState.Idle
        publishShares()
        return true
    }

    /** Called when the sharing FGS disappears; never keeps a silent Link alive. */
    fun onSharingServiceStopped() {
        VfsRelayDiagnostics.record("foreground_stopped")
        reconnectJob?.cancel()
        manualClose = true
        heartbeatJob?.cancel()
        linkGate.clear()
        client?.close(1000, "sharing service stopped")
        client = null
        if (_state.value is VfsRelayState.Connecting ||
            _state.value is VfsRelayState.Connected ||
            _state.value is VfsRelayState.Backoff
        ) {
            _state.value = VfsRelayState.Idle
        }
    }

    /**
     * Drops every Link bound to one Relay Server. Server settings and the
     * device account stay; clients must pair again.
     */
    suspend fun resetLinksForServer(
        context: Context,
        serverId: String,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensure(context)
                checkStore()
                val settings = serverStore!!.load()
                val server =
                    settings.server(serverId)
                        ?: throw RelayProvisionException("NO_SERVER", "Relay Server not found.", false)
                val records = repository().load().filter { it.serverId == serverId }
                val selected = settings.selectedServerId == serverId
                for (record in records) {
                    if (selected &&
                        client?.isOpen() == true &&
                        record.revokedAt == null &&
                        record.revokingAt == null &&
                        record.registrationState == VfsShareRecord.STATE_REGISTERED
                    ) {
                        // Best effort: the local key is removed either way, so a
                        // missed tombstone only leaves an unreachable remote Link.
                        val controlId = RelayCrypto.randomToken(16)
                        sendText(RelayWire.unregisterControl(controlId, record.linkId, "revoked"))
                    }
                    codes.remove(record.shareId)
                    expiryJobs.remove(record.shareId)?.cancel()
                    sourceCache.remove(record.shareId)
                    revokedLinkIds.add(record.linkId)
                    responseCache.keys.removeIf { it.startsWith("${record.linkId}|") }
                    pairResponseCache.keys.removeIf { it.startsWith("${record.linkId}|") }
                    repository().remove(record.shareId)
                }
                VfsRelayDiagnostics.record("links_reset", code = server.id)
                publishShares()
                if (selected) {
                    traffic.reset()
                    stopIfNoCurrentServerShares(context, server.id, server.baseUrl)
                }
            }
        }

    /**
     * Destructive recovery for DEVICE_REVOKED or a damaged Share store. The
     * caller must show an explicit confirmation: this also resets the shared
         */
    suspend fun resetShareFilesData(context: Context): Result<Unit> =
        withContext(Dispatchers.IO) { resetShareFilesDataResult(context) }

    private suspend fun resetShareFilesDataResult(context: Context): Result<Unit> =
        runCatching {
            ensure(context)
            reconnectJob?.cancel()
            manualClose = true
            heartbeatJob?.cancel()
            client?.close(1000, "share files reset")
            client = null
            target = null
            relayApiKey = null
            linkGate.clear()
            val app = appContext ?: context.applicationContext
            val vfs = File(app.noBackupFilesDir, "vfs")
            File(vfs, "relay").deleteRecursively()
            File(vfs, "device-secrets").deleteRecursively()
            File(vfs, "pending").deleteRecursively()
            codes.clear()
            responseCache.clear()
            pairResponseCache.clear()
            sourceCache.clear()
            revokedLinkIds.clear()
            traffic.reset()
            dataRequests.set(0)
            dataErrors.set(0)
            pairRequests.set(0)
            pairErrors.set(0)
            _shares.value = emptyList()
            storeBlocked = false
            VfsRelayDiagnostics.record("vfs_data_reset")
            synchronized(this) {
                appContext = null
                shareStore = null
                shareRepository = null
                serverStore = null
            }
            ensure(app)
            _state.value = VfsRelayState.Idle
            VfsSharingService.stop(app)
        }

    fun sharesForDisplay(): List<VfsRelayShareView> = _shares.value

    /**
     * Sanitized VFS observability for the diagnostics scope. IDs, link labels
     * and state codes only; no keys, file paths or payloads.
     */
    private fun diagnosticsSnapshot(): JsonObject =
        runCatching {
            val settings = runCatching { serverStore?.load() }.getOrNull()
            val selected = settings?.selectedServer()
            val account =
                selected?.let { server ->
                    serverStore?.let { store ->
                        runCatching { store.account(server.id) }.getOrNull()
                    }
                }
            val records = runCatching { repository().load() }.getOrNull().orEmpty()
            val state = _state.value
            buildJsonObject {
                put("available", true)
                put("generated_at", System.currentTimeMillis())
                put("app_version", BuildConfig.VERSION_NAME)
                put("android_sdk", Build.VERSION.SDK_INT)
                put("android_release", Build.VERSION.RELEASE)
                put("device_manufacturer", Build.MANUFACTURER)
                put("device_model", Build.MODEL)
                put("process_started_at", processStartedAt)
                put("state", relayStateCode(state))
                when (state) {
                    is VfsRelayState.Connecting -> {
                        VfsRelayDiagnostics.sanitizeDetail(state.message)?.let { put("state_message", it) }
                    }

                    is VfsRelayState.Backoff -> {
                        VfsRelayDiagnostics.sanitizeDetail(state.message)?.let { put("state_message", it) }
                        put("retry_at", state.retryAtMs)
                    }

                    is VfsRelayState.Error -> {
                        VfsRelayDiagnostics.sanitizeDetail(state.message)?.let { put("state_message", it) }
                        VfsRelayDiagnostics.sanitizeDetail(state.actionable)?.let { put("state_actionable", it) }
                        put("reset_recommended", state.resetRecommended)
                    }

                    else -> Unit
                }
                put("desired_connected", settings?.desiredConnected == true)
                put("client_open", client?.isOpen() == true)
                put("foreground_service", VfsSharingService.isActive())
                put("reconnect_attempt", reconnectAttempt)
                lastInboundAt.takeIf { it > 0 }?.let { inbound ->
                    put("last_inbound_at", inbound)
                    put("last_inbound_age_ms", (System.currentTimeMillis() - inbound).coerceAtLeast(0))
                }
                put("manual_close", manualClose)
                put("client_generation", clientGeneration)
                put("selected_server_id", selected?.id.orEmpty())
                put("selected_server_name", selected?.name.orEmpty())
                put("relay_id", account?.relayId.orEmpty())
                put("device_id", account?.deviceId.orEmpty())
                put("api_key_id", account?.apiKeyId.orEmpty())
                put(
                    "links",
                    buildJsonArray {
                        records.forEach { record -> add(linkDiagnostics(record, settings)) }
                    },
                )
                put(
                    "counts",
                    buildJsonObject {
                        put("total", records.size)
                        put("registered", records.count { it.registrationState == VfsShareRecord.STATE_REGISTERED && it.revokedAt == null })
                        put("pending", records.count { it.registrationState == VfsShareRecord.STATE_PENDING && it.revokedAt == null })
                        put("failed", records.count { it.registrationState == VfsShareRecord.STATE_FAILED && it.revokedAt == null })
                        put("stopped", records.count { it.stopped && it.revokedAt == null })
                        put("revoked", records.count { it.revokedAt != null })
                        put("pairing_active", records.count { it.pairState == VfsShareRecord.PAIR_ACTIVE && it.revokedAt == null })
                    },
                )
                put("bytes_sent", traffic.snapshot().bytesSent)
                put("bytes_received", traffic.snapshot().bytesReceived)
                put("requests", dataRequests.get())
                put("request_errors", dataErrors.get())
                put("pair_requests", pairRequests.get())
                put("pair_errors", pairErrors.get())
                put("event_count", VfsRelayDiagnostics.eventCount())
                put("event_log_bytes", VfsRelayDiagnostics.eventLogBytes())
                put("recent_events", VfsRelayDiagnostics.events(100))
            }
        }.getOrElse {
            buildJsonObject {
                put("available", false)
                put("error", "snapshot_failed")
            }
        }

    private fun linkDiagnostics(
        record: VfsShareRecord,
        settings: VfsRelayServerFile?,
    ): JsonObject {
        val selected = settings?.selectedServer()
        return buildJsonObject {
            put("label", record.label)
            put("link_id", record.linkId)
            put("server_id", record.serverId)
            put("status", RelayRuntimePolicy.shareStatus(record, selected?.id, selected?.baseUrl))
            put("registration_state", record.registrationState)
            put("pair_state", record.pairState)
            put("stopped", record.stopped)
            put("generation", record.generation)
            put("created_at", record.createdAt)
            record.registeredAt?.let { put("registered_at", it) }
            record.pairedAt?.let { put("paired_at", it) }
            record.lastUsedAt?.let { put("last_used_at", it) }
            record.pairExpiresAt?.let { put("pair_expires_at", it) }
            record.revokedAt?.let { put("revoked_at", it) }
            VfsRelayDiagnostics.sanitizeDetail(record.lastError)?.let { put("last_error", it) }
            put(
                "scopes",
                buildJsonArray {
                    RelayRoots.scopesSorted(record.concreteScopes).forEach { add(JsonPrimitive(it)) }
                },
            )
        }
    }

    private fun relayStateCode(state: VfsRelayState?): String =
        when (state) {
            VfsRelayState.Idle -> "idle"
            is VfsRelayState.Connecting -> "connecting"
            is VfsRelayState.Connected -> "connected"
            is VfsRelayState.Backoff -> "backoff"
            is VfsRelayState.Error -> "error"
            null -> "unknown"
        }

    private fun relayErrorCode(error: Throwable): String =
        (error as? RelayProvisionException)?.code ?: error.javaClass.simpleName

    private fun sendText(text: String): Boolean {
        val sent = client?.send(text) == true
        if (sent) traffic.addSent(text.toByteArray(Charsets.UTF_8).size.toLong())
        return sent
    }

    private fun sendBinary(payload: ByteArray): Boolean {
        val sent = client?.sendBinary(payload) == true
        if (sent) traffic.addSent(payload.size.toLong())
        return sent
    }

    private fun connectedState(): VfsRelayState.Connected {
        val sample = traffic.snapshot()
        return VfsRelayState.Connected(
            shares = _shares.value,
            totalBytesSent = sample.bytesSent,
            totalBytesReceived = sample.bytesReceived,
            uplinkBps = sample.uplinkBps,
            downlinkBps = sample.downlinkBps,
        )
    }

    private fun ensureTrafficSampler() {
        if (trafficJob?.isActive == true) return
        traffic.openWindow()
        trafficJob =
            scope.launch {
                while (isActive) {
                    delay(1_000)
                    if (client?.isOpen() != true) break
                    traffic.sample()
                    if (client?.isOpen() == true && _state.value is VfsRelayState.Connected) {
                        _state.value = connectedState()
                    }
                }
            }
    }

    private fun publishConnected() {
        publishShares()
        if (client?.isOpen() == true) {
            _state.value = connectedState()
            ensureTrafficSampler()
        }
    }

    private fun publishServers() {
        val settings = serverStore?.load() ?: return
        _selectedServerId.value = settings.selectedServerId
        _servers.value =
            settings.servers.map { server ->
                VfsRelayServerView(
                    id = server.id,
                    name = server.name,
                    endpoint = server.baseUrl,
                    selected = server.id == settings.selectedServerId,
                )
            }
    }

    private fun publishShares() {
        val settings = runCatching { serverStore?.load() }.getOrNull()
        val selected = settings?.selectedServer()
        val records = runCatching { repository().load() }.getOrNull() ?: return
        val serverIds = settings?.servers?.map { it.id }?.toSet().orEmpty()
        val visible = records.filter { it.serverId in serverIds }
        val views =
            visible.map { record ->
                VfsRelayShareView(
                    shareId = record.shareId,
                    serverId = record.serverId,
                    label = record.label,
                    linkId = record.linkId,
                    status =
                        RelayRuntimePolicy.shareStatus(
                            record,
                            selected?.id,
                            selected?.baseUrl,
                        ),
                    scopes = record.scopes,
                    pairedAt = record.pairedAt,
                    lastUsedAt = record.lastUsedAt,
                    pairExpiresAt = record.pairExpiresAt,
                    error = record.lastError,
                    stopped = record.stopped,
                    selectedUris = record.selectedUris,
                )
            }
        _shares.value = views
        if (_state.value is VfsRelayState.Connected) {
            _state.value = connectedState()
        }
    }

    private fun latestShare(shareId: String): VfsShareRecord? =
        runCatching { repository().load().firstOrNull { it.shareId == shareId } }.getOrNull()

    private fun removeShare(shareId: String) {
        repository().remove(shareId)
        sourceCache.remove(shareId)
        publishShares()
    }

    private fun releaseDroppedUriPermissions(
        context: Context,
        previous: List<String>,
        next: List<String>,
    ) {
        val dropped = previous.toSet() - next.toSet()
        if (dropped.isEmpty()) return
        val stillUsed =
            runCatching { repository().load() }
                .getOrDefault(emptyList())
                .flatMap { it.selectedUris }
                .toSet()
        val resolver = context.applicationContext.contentResolver
        for (raw in dropped) {
            if (raw in stillUsed) continue
            val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: continue
            runCatching {
                resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    private fun recordLastUsed(shareId: String) {
        val updated =
            runCatching {
                repository().markLastUsed(shareId, System.currentTimeMillis(), LAST_USED_THROTTLE_MS)
            }.getOrNull() ?: return
        if (updated.lastUsedAt != null) publishShares()
    }

    private suspend fun markPairExpired(
        record: VfsShareRecord,
        pairId: String,
    ) {
        codes.remove(record.shareId)
        val expired =
            runCatching {
                repository().update(record.shareId) { current ->
                    if (current.revokedAt != null ||
                        current.pairState != VfsShareRecord.PAIR_ACTIVE ||
                        current.pairId != pairId
                    ) {
                        null
                    } else {
                        current.nextPairState(
                            VfsShareRecord.PAIR_EXPIRED,
                            expiresAt = null,
                        )
                    }
                }
            }.getOrNull()
        if (expired != null) sendPairState(expired)
    }

    private fun normalizeAfterProcessDeath() {
        val records = repository().load()
        var changed = false
        val updated =
            records.map { record ->
                if (record.pairState == VfsShareRecord.PAIR_ACTIVE && codes.get(record.shareId) == null) {
                    changed = true
                    record.nextPairState(
                        VfsShareRecord.PAIR_EXPIRED,
                        expiresAt = null,
                    )
                } else {
                    record
                }
            }
        if (changed) repository().replaceAll(updated)
        publishShares()
    }

    private fun sanitizeLabel(label: String): String =
        label
            .filter { !Character.isISOControl(it) && it != '|' }
            .trim()
            .take(64)

    private fun repository(): VfsShareRepository =
        shareRepository ?: throw RelayProvisionException(
            "STORE_UNAVAILABLE",
            "VFS is not initialized yet. Try again.",
            true,
        )

    private fun checkStore() {
        if (storeBlocked) {
            throw RelayProvisionException(
                "SHARE_STORE_CORRUPT",
                "The Link list is damaged. Restore or remove noBackupFilesDir/vfs/relay/shares.json first.",
                false,
            )
        }
    }

    private fun egress(): VfsRelayEgress =
        egressInstance ?: throw RelayProvisionException(
            "EGRESS_UNAVAILABLE",
            "VFS is not initialized yet. Try again.",
            true,
        )

    private fun provisioner(): VfsRelayApiKeyProvisioner =
        provisionerInstance ?: throw RelayProvisionException(
            "EGRESS_UNAVAILABLE",
            "VFS is not initialized yet. Try again.",
            true,
        )

    private fun isResetRecommended(error: Throwable): Boolean =
        error is RelayProvisionException &&
            error.code in setOf("DEVICE_REVOKED", "SHARE_STORE_CORRUPT")

    private data class CachedResponse(
        val json: String,
        val expiresAt: Long,
    )

    private data class RelayDispatch(
        val payload: ByteArray,
        val bytesRead: Int,
        val cache: Boolean = true,
    )
}

/** Two sealed chunks. The next chunk is sealed while these are still written. */
private const val STREAM_SEND_QUEUE = RelayWire.STREAM_CHUNK_BYTES.toLong() * 2
