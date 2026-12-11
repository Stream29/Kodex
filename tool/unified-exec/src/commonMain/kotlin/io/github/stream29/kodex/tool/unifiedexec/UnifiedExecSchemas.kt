package io.github.stream29.kodex.tool.unifiedexec

import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.schema.json.PropertyBuilder

public actual val SpawnTerminalParametersSchema: ObjectPropertyDefinition =
    PropertyBuilder().obj {
        additionalProperties = false
        property("cmd") {
            required = true
            string { description = "Nonblank shell command to execute in a pseudoterminal." }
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
            string { description = ExecCommandShellDescription }
        }
        property("max_output_tokens") {
            integer {
                minimum = 1.0
                description = OutputBudgetDescription
            }
        }
    }

public actual val ExecCommandParametersSchema: ObjectPropertyDefinition =
    PropertyBuilder().obj {
        additionalProperties = false
        property("cmd") {
            required = true
            string { description = "Shell command to execute in a pseudoterminal." }
        }
        property("name") {
            required = true
            string { description = TerminalIntentDescription }
        }
        property("workdir") {
            string { description = "Working directory for the command. Defaults to the turn cwd." }
        }
        property("yield_time_ms") {
            required = true
            integer { description = renderExecCommandYieldTimeDescription(execCommandHostPlatform) }
        }
        property("max_output_tokens") {
            integer { description = OutputBudgetDescription }
        }
        property("shell") {
            string { description = ExecCommandShellDescription }
        }
    }

private const val TerminalIntentDescription: String =
    "Short, specific, single-line intent in the conversation's language. " +
        "Describe what the command is for; do not copy the command, include sensitive literals, or claim success."

private const val OutputBudgetDescription: String =
    "Output token budget. Defaults to 10000 tokens; larger requests may be capped by policy."
