package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.isBusinessOpaqueReference
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlin.jvm.JvmInline

public const val BusinessSubscriptionMaxPerStream: Int = 256

/** Ephemeral reference identifying one open multiplexed SSE subscription stream; never a credential. */
@JvmInline
@Serializable
public value class SubscriptionStreamRef(public val value: String) {
    init {
        require(isBusinessOpaqueReference(value)) { "Invalid subscription stream reference" }
    }
}

/**
 * Canonical route-addressed subscription target. [routeId] must name a registered multiplexable
 * stream route; [path], [query], and [body] undergo the same URL token decoding and request-body
 * schema/size validation on the server as direct per-route HTTP requests.
 */
@Serializable
public data class BusinessSubscriptionTarget(
    public val routeId: String,
    public val path: Map<String, String> = emptyMap(),
    public val query: Map<String, String> = emptyMap(),
    public val body: String? = null,
) {
    init {
        require(routeId.isNotBlank() && routeId.length <= 16) { "Invalid subscription routeId." }
    }
}

@Serializable
public data class BusinessSubscriptionItem(
    public val subId: Long,
    public val requestId: String,
    public val target: BusinessSubscriptionTarget,
) {
    init {
        require(subId > 0L) { "Subscription ID must be positive." }
        require(requestId.isNotBlank() && requestId.length <= 128) { "Invalid subscription requestId." }
    }
}

@Serializable
public data class OpenSubscriptionStreamRequest(
    public val subscriptions: List<BusinessSubscriptionItem> = emptyList(),
) {
    init {
        require(subscriptions.size <= BusinessSubscriptionMaxPerStream) { "Too many initial subscriptions." }
    }
}

@Serializable
public data class UpdateSubscriptionStreamRequest(
    public val revision: Long,
    public val subscribe: List<BusinessSubscriptionItem> = emptyList(),
    public val unsubscribe: List<Long> = emptyList(),
) {
    init {
        require(revision > 0L) { "Subscription stream revision must be positive." }
        require(subscribe.size <= BusinessSubscriptionMaxPerStream) { "Too many subscribe entries." }
        require(unsubscribe.size <= BusinessSubscriptionMaxPerStream * 4) { "Too many unsubscribe entries." }
        require(unsubscribe.all { it > 0L }) { "Unsubscribe IDs must be positive." }
    }
}

@Serializable
public sealed interface SubscriptionStreamFrame {
    @Serializable
    @SerialName("opened")
    public data class Opened(public val streamRef: SubscriptionStreamRef) : SubscriptionStreamFrame

    @Serializable
    @SerialName("snapshot")
    public data class Snapshot(
        public val subId: Long,
        public val value: JsonElement,
    ) : SubscriptionStreamFrame

    @Serializable
    @SerialName("text")
    public data class Text(
        public val subId: Long,
        public val text: String,
    ) : SubscriptionStreamFrame

    @Serializable
    @SerialName("eof")
    public data class SubEof(public val subId: Long) : SubscriptionStreamFrame

    @Serializable
    @SerialName("error")
    public data class SubError(
        public val subId: Long,
        public val error: BusinessError,
    ) : SubscriptionStreamFrame
}
