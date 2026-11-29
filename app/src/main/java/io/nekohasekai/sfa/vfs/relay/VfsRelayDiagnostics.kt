package io.nekohasekai.sfa.vfs.relay

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.ArrayDeque

/**
 * Bounded VFS lifecycle trace. It records connection, registration, pairing,
 * stop/revoke and request errors so a VFS-only delivery can be used for
 * robustness checks. Events never contain keys or payloads; request errors may
 * include a bounded request path.
 *
 * The JSONL file lives under `filesDir/diagnostics`, which makes it readable
 * through `app.files`. The in-memory ring and the file are both bounded; the
 * file is rewritten from the ring when either limit is reached.
 */
object VfsRelayDiagnostics {
    private const val MAX_EVENTS = 500
    private const val MAX_FILE_LINES = 1000
    private const val MAX_FILE_BYTES = 256 * 1024
    private const val MAX_DETAIL = 240
    const val EVENT_FILE_NAME = "vfs-events.jsonl"

    private val lock = Any()
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    private val events = ArrayDeque<DiagnosticEvent>()
    private var file: File? = null
    private var lineCount = 0

    @Volatile
    private var snapshotProvider: (() -> JsonObject)? = null

    /** Prepares the event file; a second call with the same directory is a no-op. */
    fun initialize(dir: File) {
        val target = File(dir, EVENT_FILE_NAME)
        synchronized(lock) {
            if (file == target) return
            file = target
            snapshotProvider = null
            events.clear()
            lineCount = 0
            loadLocked()
        }
    }

    fun setSnapshotProvider(provider: () -> JsonObject) {
        snapshotProvider = provider
    }

    /** Runtime state plus the most recent events. Empty when VFS is not ready. */
    fun snapshot(): JsonObject {
        val provider = snapshotProvider
            ?: return buildJsonObject { put("available", false) }
        return runCatching(provider).getOrElse {
            buildJsonObject {
                put("available", false)
                put("error", "snapshot_failed")
            }
        }
    }

    fun events(limit: Int = 100): JsonArray =
        synchronized(lock) {
            val retained = if (limit <= 0) emptyList() else events.toList().takeLast(limit)
            buildJsonArray {
                retained.forEach { add(it.toJson()) }
            }
        }

    fun eventCount(): Int = synchronized(lock) { events.size }

    fun eventLogBytes(): Long = synchronized(lock) { file?.length() ?: 0L }

    fun record(
        event: String,
        linkId: String? = null,
        code: String? = null,
        detail: String? = null,
        path: String? = null,
    ) {
        val entry =
            DiagnosticEvent(
                ts = System.currentTimeMillis(),
                event = cleanToken(event, 64) ?: "unknown",
                linkId = cleanToken(linkId, 64),
                code = cleanToken(code, 96),
                detail = sanitizeDetail(detail),
                path = cleanToken(path, 512),
            )
        synchronized(lock) {
            events.addLast(entry)
            trimLocked()
            writeLocked(entry)
        }
    }

    /**
     * Keeps diagnostic details shareable: no bearer values, Relay API keys or
     * URLs. Callers pass only bounded request paths, never content or keys.
     */
    internal fun sanitizeDetail(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val flattened = raw.replace('\n', ' ').replace('\r', ' ')
        val redacted =
            flattened
                .replace(bearer, "$1[redacted]")
                .replace(apiKey, "[redacted]")
                .replace(assignment, "$1=[redacted]")
                .replace(url, "[url]")
                .filter { !Character.isISOControl(it) }
                .trim()
        return redacted.take(MAX_DETAIL).ifBlank { null }
    }

    internal fun clearForTests() {
        synchronized(lock) {
            events.clear()
            file = null
            lineCount = 0
            snapshotProvider = null
        }
    }

    private fun loadLocked() {
        val target = file ?: return
        if (!target.isFile) return
        runCatching {
            target.useLines { lines ->
                lines.forEach { line ->
                    if (line.isBlank()) return@forEach
                    lineCount++
                    decode(line)?.let { event ->
                        events.addLast(event)
                        trimLocked()
                    }
                }
            }
        }.onFailure {
            events.clear()
            lineCount = 0
        }
    }

    private fun writeLocked(entry: DiagnosticEvent) {
        val target = file ?: return
        runCatching {
            target.parentFile?.mkdirs()
            val line = encode(entry)
            val lineBytes = line.toByteArray(Charsets.UTF_8).size + 1
            if (lineCount >= MAX_FILE_LINES || target.length() + lineBytes > MAX_FILE_BYTES) {
                val retained =
                    events.joinToString("\n") { encode(it) }
                target.writeText(if (retained.isEmpty()) "" else "$retained\n", Charsets.UTF_8)
                lineCount = events.size
            } else {
                target.appendText(line + "\n", Charsets.UTF_8)
                lineCount++
            }
        }
    }

    private fun trimLocked() {
        while (events.size > MAX_EVENTS) events.removeFirst()
    }

    private fun encode(entry: DiagnosticEvent): String =
        json.encodeToString(DiagnosticEvent.serializer(), entry)

    private fun decode(line: String): DiagnosticEvent? =
        runCatching { json.decodeFromString(DiagnosticEvent.serializer(), line) }.getOrNull()

    private fun cleanToken(
        raw: String?,
        max: Int,
    ): String? {
        if (raw.isNullOrBlank()) return null
        return raw
            .filter { !Character.isISOControl(it) }
            .trim()
            .take(max)
            .ifBlank { null }
    }

    private val bearer = Regex("(?i)(bearer\\s+)[^\\s,;]+")
    private val apiKey = Regex("\\brak_[A-Za-z0-9_-]{16,}")
    private val assignment =
        Regex("(?i)\\b(token|access_token|api_key|apikey|secret|password|passwd|pwd|key)\\b\\s*[=:]\\s*[^\\s,;\"']+")
    private val url = Regex("https?://\\S+")

    @Serializable
    private data class DiagnosticEvent(
        val ts: Long,
        val event: String,
        @SerialName("link_id") val linkId: String? = null,
        val code: String? = null,
        val detail: String? = null,
        val path: String? = null,
    ) {
        fun toJson(): JsonObject =
            buildJsonObject {
                put("ts", ts)
                put("event", event)
                linkId?.let { put("link_id", it) }
                code?.let { put("code", it) }
                detail?.let { put("detail", it) }
                path?.let { put("path", it) }
            }
    }
}
