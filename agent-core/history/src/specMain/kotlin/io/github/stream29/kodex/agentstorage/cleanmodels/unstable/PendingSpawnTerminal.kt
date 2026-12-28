package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SpawnScriptToolName
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Local command waiting to spawn a terminal, optionally pre-bound to a durable `(terminalId, dispatchTicket)` pair. */
@Serializable
@SerialName("spawn_terminal")
public data class PendingSpawnTerminal(
    @SerialName("call_id")
    override val callId: String,
    @SerialName("item_id")
    override val itemId: ResponseItemId? = null,
    public val arguments: SpawnTerminalArguments,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("terminal_id")
    public val terminalId: ScriptRunRef? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("dispatch_ticket")
    public val dispatchTicket: String? = null,
) : PendingToolCall {
    init {
        require((terminalId == null) == (dispatchTicket == null)) {
            "PendingSpawnTerminal terminalId and dispatchTicket must be either both null or both present."
        }
        require(dispatchTicket == null || dispatchTicket.isNotBlank()) {
            "PendingSpawnTerminal dispatchTicket must not be blank."
        }
    }

    override val toolName: String get() = SpawnScriptToolName
    override val toolNamespace: String? get() = null
}
