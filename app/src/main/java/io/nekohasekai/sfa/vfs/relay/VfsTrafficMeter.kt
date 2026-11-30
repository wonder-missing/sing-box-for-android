package io.nekohasekai.sfa.vfs.relay

/**
 * Bytes on the provider WebSocket. Rates are the last sampled window and
 * fall to 0 B/s when that window has no new bytes.
 */
class VfsTrafficMeter(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    data class Snapshot(
        val bytesSent: Long,
        val bytesReceived: Long,
        val uplinkBps: Long,
        val downlinkBps: Long,
    )

    private val lock = Any()
    private var bytesSent = 0L
    private var bytesReceived = 0L
    private var windowSent = 0L
    private var windowReceived = 0L
    private var windowStartedAt = 0L
    private var uplinkBps = 0L
    private var downlinkBps = 0L

    fun addSent(bytes: Long) =
        synchronized(lock) {
            if (bytes > 0) bytesSent += bytes
        }

    fun addReceived(bytes: Long) =
        synchronized(lock) {
            if (bytes > 0) bytesReceived += bytes
        }

    /** Start a rate window at the current totals so the first sample is one interval. */
    fun openWindow(atMs: Long = nowMs()) =
        synchronized(lock) {
            windowSent = bytesSent
            windowReceived = bytesReceived
            windowStartedAt = atMs
        }

    fun sample(atMs: Long = nowMs()): Snapshot =
        synchronized(lock) {
            val elapsed = (atMs - windowStartedAt).coerceAtLeast(1L)
            uplinkBps = (bytesSent - windowSent) * 1000L / elapsed
            downlinkBps = (bytesReceived - windowReceived) * 1000L / elapsed
            windowSent = bytesSent
            windowReceived = bytesReceived
            windowStartedAt = atMs
            snapshotLocked()
        }

    fun snapshot(): Snapshot = synchronized(lock) { snapshotLocked() }

    fun reset() =
        synchronized(lock) {
            bytesSent = 0
            bytesReceived = 0
            windowSent = 0
            windowReceived = 0
            windowStartedAt = nowMs()
            uplinkBps = 0
            downlinkBps = 0
        }

    private fun snapshotLocked() =
        Snapshot(
            bytesSent = bytesSent,
            bytesReceived = bytesReceived,
            uplinkBps = uplinkBps,
            downlinkBps = downlinkBps,
        )
}
