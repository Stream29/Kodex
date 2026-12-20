package io.github.stream29.kodex.agentstorage.cleanmodels

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public sealed interface AwaitTimeoutAnchor {
    public val revertClock: Long

    @Serializable @SerialName("builtin")
    public data class Builtin(override val revertClock: Long, public val callId: String) : AwaitTimeoutAnchor {
        init { require(revertClock >= 0L && callId.isNotBlank()) }
    }

    @Serializable @SerialName("acp")
    public data class Acp(
        override val revertClock: Long,
        public val turnClock: Long,
        public val promptSeq: Long,
        /** Recheck these targets for an occurrence before settling the timeout. */
        public val eventIds: List<String> = emptyList(),
    ) : AwaitTimeoutAnchor {
        init { require(revertClock >= 0L && turnClock >= 0L && promptSeq > 0L) }
    }
}
