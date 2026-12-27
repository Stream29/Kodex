package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** `await_event` call with execution-only deadline anchor. */
@Serializable
@SerialName("await_event")
public data class PendingAwait(
    @SerialName("call_id")
    public override val callId: String,
    @SerialName("item_id")
    public override val itemId: ResponseItemId? = null,
    public val arguments: AwaitEventArguments,
    @SerialName("timeout_at")
    override val timeoutAt: Instant? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("immediate_outcome")
    public val immediateOutcome: EventOutcome.Occurred? = null,
    /** The result is already fixed, but its body is not part of public history. */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("outcome_frozen")
    public val outcomeFrozen: Boolean = false,
) : PendingAwaitRecord {
    init {
        require((arguments.timeoutDelay != null) == (timeoutAt != null)) {
            "Pending await_event with timeout must carry its original timeout_at."
        }
    }

    public override val toolName: String = "await_event"
    public override val toolNamespace: String? = null
}
