package io.nekohasekai.sfa.vfs.relay

import java.io.IOException

/**
 * The Relay WebSocket went away while a `get` stream was being written.
 * It is a transport failure, not a missing or unreadable shared file, so
 * sources must let it escape instead of mapping it to `not_found`.
 */
internal class RelayStreamSendFailed : IOException()
