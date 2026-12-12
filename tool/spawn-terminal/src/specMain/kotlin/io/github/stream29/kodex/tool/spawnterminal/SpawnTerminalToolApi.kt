@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.tool.spawnterminal

import io.github.stream29.kodex.openai.ResponsesApiTool
import kotlinx.schema.json.ObjectPropertyDefinition

public expect val SpawnTerminalParametersSchema: ObjectPropertyDefinition

public object SpawnTerminalTools {
    public const val Name: String = "spawn_terminal"

    public val spec: ResponsesApiTool
        get() = SpawnTerminalToolImplementation.spec
}

internal expect object SpawnTerminalToolImplementation {
    val spec: ResponsesApiTool
}
