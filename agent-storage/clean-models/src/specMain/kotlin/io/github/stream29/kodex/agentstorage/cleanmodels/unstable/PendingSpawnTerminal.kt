package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Local command waiting to spawn a terminal. */
@Serializable
@SerialName("spawn_terminal")
public data class PendingSpawnTerminal(
    @SerialName("call_id")
    override val callId: String,
    @SerialName("item_id")
    override val itemId: ResponseItemId? = null,
    public val arguments: SpawnTerminalArguments,
) : PendingToolCall {
    override val toolName: String get() = "spawn_terminal"
    override val toolNamespace: String? get() = null
}
