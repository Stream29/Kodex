package io.github.stream29.kodex.env.protocol

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpV1SessionUpdate
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Observations from one process, not control frames or authority to deliver to a turn.
 * The attachment owner must match the external session and the active prompt gate before
 * forwarding an update. Config observations also occur during attach, before any prompt.
 */
@Serializable
public sealed interface AcpBridgeEvent {
    public val generation: ConnectionGeneration
    public val bridgeId: String

    @Serializable
    @SerialName("config")
    public data class Config(
        override val generation: ConnectionGeneration,
        override val bridgeId: String,
        public val externalSessionId: String,
        public val configRev: Long,
        public val options: List<AcpConfigOption>,
    ) : AcpBridgeEvent {
        init { require(configRev > 0) }
        override fun toString(): String = "AcpBridgeEvent.Config(rev=$configRev, options=${options.size})"
    }

    @Serializable
    @SerialName("update")
    public data class Update(
        override val generation: ConnectionGeneration,
        override val bridgeId: String,
        public val update: AcpV1SessionUpdate,
    ) : AcpBridgeEvent
}
