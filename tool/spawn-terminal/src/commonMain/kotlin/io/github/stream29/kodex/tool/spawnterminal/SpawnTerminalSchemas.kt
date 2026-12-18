package io.github.stream29.kodex.tool.spawnterminal

import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.schema.json.PropertyBuilder

internal const val SpawnTerminalShellDescription: String =
    "Shell name from the target environment's available shells (see `<shells>` in `<environment_context>` or `kodex shell list`). " +
        "Defaults to the environment's default shell; derived or non-POSIX shells execute `cmd` directly in their target environment."

public actual val SpawnTerminalParametersSchema: ObjectPropertyDefinition =
    PropertyBuilder().obj {
        additionalProperties = false
        property("cmd") {
            required = true
            string {
                description = "Nonblank command or source text to execute in a pseudoterminal, interpreted directly by the selected `shell` " +
                    "(for example, Python or JavaScript source directly when `shell` is `python` or `node`, or raw target input for a derived shell)."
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
        property("shell") {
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
