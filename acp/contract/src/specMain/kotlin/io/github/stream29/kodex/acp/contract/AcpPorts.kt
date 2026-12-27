package io.github.stream29.kodex.acp.contract

import kotlinx.coroutines.flow.Flow

/**
 * Layer 0: raw stdio byte-stream JSON-RPC transport bound to one device daemon bridge.
 *
 * Enters terminal closed state on WSS disconnect or child exit; never silently reconnects or replays.
 */
public interface AcpTransport : AutoCloseable {
    public val bridgeId: String? get() = null
    public val isOpen: Boolean
    public val incomingLines: Flow<String>
    public suspend fun sendLine(jsonRpcLine: String)
    /** Abort without waiting for a potentially blocked write or a normal drain barrier. */
    public fun closeUrgently()
}
