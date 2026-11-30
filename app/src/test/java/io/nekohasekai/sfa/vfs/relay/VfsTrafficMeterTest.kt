package io.nekohasekai.sfa.vfs.relay

import org.junit.Assert.assertEquals
import org.junit.Test

class VfsTrafficMeterTest {
    @Test
    fun sampleReportsBytesPerSecondAndIdleFallsToZero() {
        var now = 1_000L
        val meter = VfsTrafficMeter { now }
        meter.openWindow()
        meter.addSent(2_000)
        meter.addReceived(500)
        now = 2_000
        val first = meter.sample()
        assertEquals(2_000, first.bytesSent)
        assertEquals(500, first.bytesReceived)
        assertEquals(2_000, first.uplinkBps)
        assertEquals(500, first.downlinkBps)

        now = 3_000
        val idle = meter.sample()
        assertEquals(0, idle.uplinkBps)
        assertEquals(0, idle.downlinkBps)
        assertEquals(2_000, idle.bytesSent)
    }

    @Test
    fun snapshotDoesNotAdvanceTheWindow() {
        var now = 0L
        val meter = VfsTrafficMeter { now }
        meter.openWindow()
        meter.addSent(1_000)
        val mid = meter.snapshot()
        assertEquals(1_000, mid.bytesSent)
        assertEquals(0, mid.uplinkBps)
        now = 1_000
        assertEquals(1_000, meter.sample().uplinkBps)
    }

    @Test
    fun longerWindowAveragesAndNonPositiveAddsAreIgnored() {
        var now = 0L
        val meter = VfsTrafficMeter { now }
        meter.openWindow()
        meter.addSent(0)
        meter.addSent(-5)
        meter.addReceived(2_500)
        now = 2_500
        val sample = meter.sample()
        assertEquals(0, sample.bytesSent)
        assertEquals(1_000, sample.downlinkBps)
    }

    @Test
    fun resetClearsTotalsAndRates() {
        var now = 0L
        val meter = VfsTrafficMeter { now }
        meter.openWindow()
        meter.addSent(100)
        now = 1_000
        meter.sample()
        meter.reset()
        val cleared = meter.snapshot()
        assertEquals(0, cleared.bytesSent)
        assertEquals(0, cleared.bytesReceived)
        assertEquals(0, cleared.uplinkBps)
        assertEquals(0, cleared.downlinkBps)
    }
}
