package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import io.github.stream29.kodex.openai.ResponseItemId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Local `set_cwd` call waiting for directory validation and execution. */
@Serializable
@SerialName("set_cwd")
public data class PendingSetCwd(
    @SerialName("call_id")
    override val callId: String,
    @SerialName("item_id")
    override val itemId: ResponseItemId? = null,
    @SerialName("raw_cwd")
    public val rawCwd: String,
) : PendingToolCall {
    override val toolName: String = "set_cwd"
    override val toolNamespace: String? = null
}
