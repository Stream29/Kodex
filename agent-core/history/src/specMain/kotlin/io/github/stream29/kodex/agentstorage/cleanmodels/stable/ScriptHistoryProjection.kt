package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import kotlinx.serialization.json.JsonObject

internal const val SpawnScriptToolName: String = "spawn_script"

internal expect fun projectSpawnTerminalArgumentsJson(arguments: SpawnTerminalArguments): JsonObject
internal expect fun projectSpawnTerminalOutputJson(output: SpawnTerminalOutput): JsonObject
internal expect fun projectAwaitEventArgumentsJson(arguments: AwaitEventArguments): JsonObject
internal expect fun projectAwaitEventOutputJson(output: AwaitEventOutput): JsonObject
internal expect fun StableScriptRunExitedEvent.projectedModelNotice(): String
internal expect fun Work.Event.projectedModelNotice(): String
