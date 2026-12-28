@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.tool.spawnterminal

import io.github.stream29.kodex.openai.ResponsesApiTool

internal actual object SpawnTerminalToolImplementation {
    public actual val spec: ResponsesApiTool =
        ResponsesApiTool(
            name = SpawnTerminalTools.Name,
            description = "Starts a script in a PTY under the selected interpreter (or the environment's default interpreter) and assigns a run_id. " +
                "`script` is interpreted directly by the chosen `interpreter` (for example, pass Python or JavaScript source directly for `python` / `node`, or raw target input for a custom script without wrapping in a default POSIX shell). " +
                "With a positive timeout, this call then awaits completion, interruption, or the timeout in seconds. " +
                "A timeout returns a snapshot without stopping the process. " +
                "For a daemon or server, use timeout = 0 and notify_on_exit = false " +
                "to return without waiting or receiving a background exit notification.",
            parameters = SpawnTerminalParametersSchema,
        )
}
