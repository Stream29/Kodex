package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Stable clean projection of a completed `spawn_terminal` call. */
@Serializable
@SerialName("Work.CompletedTool.SpawnTerminal")
public data class StableSpawnTerminal(
    @SerialName("call_id")
    public val callId: String,
    @SerialName("item_id")
    public val itemId: ResponseItemId? = null,
    public val arguments: SpawnTerminalArguments,
    public val result: StableSpawnTerminalResult,
) : AgentCommit.CompletedTool, ExpandableToolCommit {
    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        listOf(
            stableFunctionCall(
                callId = callId,
                itemId = itemId,
                name = SpawnScriptToolName,
                arguments = projectSpawnTerminalArgumentsJson(arguments),
            ),
            result.toFunctionOutput(callId),
        )
}

/** Completed `spawn_terminal` outcome. */
@Serializable
public sealed interface StableSpawnTerminalResult {
    /** Structured output returned by `spawn_terminal`. */
    @Serializable
    @SerialName("output")
    public data class Output(
        public val value: SpawnTerminalOutput,
    ) : StableSpawnTerminalResult

    /** Terminal spawn failed before a structured output was produced. */
    @Serializable
    @SerialName("failure")
    public data class Failure(
        public val message: String,
    ) : StableSpawnTerminalResult
}

private fun StableSpawnTerminalResult.toFunctionOutput(
    callId: String,
): ResponseItem.FunctionCallOutput =
    when (this) {
        is StableSpawnTerminalResult.Output ->
            stableTextOutput(
                callId = callId,
                text = StableToolJson.encodeToString(JsonObject.serializer(), projectSpawnTerminalOutputJson(value)),
                success = true,
            )

        is StableSpawnTerminalResult.Failure ->
            stableTextOutput(
                callId = callId,
                text = message,
                success = false,
            )
    }
