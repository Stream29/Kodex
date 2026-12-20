package io.github.stream29.kodex.tool.awaitevent

import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.schema.json.PropertyBuilder
import kotlinx.schema.json.obj

public val AwaitEventParametersSchema: ObjectPropertyDefinition =
    PropertyBuilder().obj {
        additionalProperties = false
        property("message") {
            required = true
            string {
                description = "Short, specific, single-line reason for waiting, in the conversation's language. " +
                    "Do not copy arguments, include sensitive literals, or predict the result."
            }
        }
        property("event_ids") {
            required = false
            array {
                description = "Distinct event IDs to wait for (any one wakes you). Pass known targets (such as a " +
                    "child's completion_event_id, background terminal exited_event_id, asynchronous ask " +
                    "resolved_event_id, or cross-session event IDs). Omit only for a pure timed delay/recheck " +
                    "or when waiting for unknown mailbox notifications."
                minItems = 1
                ofString { }
            }
        }
        property("timeout") {
            required = true
            integer {
                description = "Maximum wait in positive whole seconds. Always required."
                minimum = 1.0
            }
        }
    }
