package io.github.stream29.kodex.tool.spawnterminal

import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.schema.json.PropertyBuilder

internal const val SpawnTerminalShellDescription: String =
    "Interpreter name from the target environment's available interpreters (see `<interpreters>` in `<environment_context>` or `kodex script list`). " +
        "Defaults to the environment's default interpreter; custom scripts or non-POSIX interpreters execute `script` directly in their target environment."

public actual val SpawnTerminalParametersSchema: ObjectPropertyDefinition =
    PropertyBuilder().obj {
        additionalProperties = false
        property("script") {
            required = true
            string {
                description = "Nonblank script or command source text to execute in a pseudoterminal, interpreted directly by the selected `interpreter` " +
                    "(for example, Python or JavaScript source directly when `interpreter` is `python` or `node`, or raw target input for a custom script)."
            }
        }
        property("name") {
            required = true
            string { description = TerminalIntentDescription }
        }
        property("timeout") {
            required = true
            integer {
                minimum = 0.0
                description = "Maximum wait in whole seconds after spawning. Use 0 to return without waiting."
            }
        }
        property("notify_on_exit") {
            boolean {
                description = "Deliver a notification when a background terminal ends. Defaults to true."
            }
        }
        property("workdir") {
            string { description = "Working directory for the command. Defaults to the turn cwd." }
        }
        property("interpreter") {
            string { description = SpawnTerminalShellDescription }
        }
        property("max_output_tokens") {
            integer {
                minimum = 1.0
                description = OutputBudgetDescription
            }
        }
    }

private const val TerminalIntentDescription: String =
    "Short, specific, single-line intent in the conversation's language. " +
        "Describe what the command is for; do not copy the command, include sensitive literals, or claim success."

private const val OutputBudgetDescription: String =
    "Output token budget. Defaults to 10000 tokens; larger requests may be capped by policy."
