package io.nekohasekai.sfa.vfs.relay

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * HTTP and WebSocket clients for the Share Key Relay. Both use the process
 * default network, so an active sing-box VPN applies its DNS and route rules.
 * Protecting the socket or binding it to the physical NIC skips MagicDNS and
 * sends a Tailscale name to the public Funnel addresses.
 */
class VfsRelayEgress {
    fun httpClient(): OkHttpClient =
        baseClient()
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()

    fun relayClient(): OkHttpClient =
        baseClient()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            // The runtime owns application-level ping/pong. OkHttp pings would
            // close a slow-but-healthy mobile link on their own 20s deadline.
            .build()

    private fun baseClient(): OkHttpClient.Builder =
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
}
