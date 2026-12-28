package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SpawnScriptToolName
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Waits for a terminal that has already started and must not be spawned again. */
@Serializable
@SerialName("spawn_terminal_await")
public data class PendingSpawnTerminalAwait(
    @SerialName("call_id")
    override val callId: String,
    @SerialName("item_id")
    override val itemId: ResponseItemId? = null,
    public val arguments: SpawnTerminalArguments,
    @SerialName("terminal_id")
    public val terminalId: ScriptRunRef,
    @SerialName("started_at")
    public val startedAt: Instant,
    @SerialName("timeout_at")
    override val timeoutAt: Instant,
) : PendingAwaitRecord {
    override val toolName: String get() = SpawnScriptToolName
    override val toolNamespace: String? get() = null
}
