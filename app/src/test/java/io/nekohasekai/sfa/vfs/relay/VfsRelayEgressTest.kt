package io.nekohasekai.sfa.vfs.relay

import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import javax.net.SocketFactory

class VfsRelayEgressTest {
    @Test
    fun clientsUseTheProcessNetwork() {
        val egress = VfsRelayEgress()
        val http = egress.httpClient()
        val relay = egress.relayClient()
        assertSame(Dns.SYSTEM, http.dns)
        assertSame(Dns.SYSTEM, relay.dns)
        assertSame(SocketFactory.getDefault(), http.socketFactory)
        assertSame(SocketFactory.getDefault(), relay.socketFactory)
        assertEquals(20_000, http.readTimeoutMillis)
        assertEquals(20_000, http.writeTimeoutMillis)
        assertEquals(0, relay.readTimeoutMillis)
        assertEquals(15_000, relay.writeTimeoutMillis)
        assertEquals(0, relay.pingIntervalMillis)
    }
}
