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
                description = "Wait for any of these distinct event IDs. Required if timeout is omitted."
                minItems = 1
                ofString { }
            }
        }
        property("timeout") {
            required = false
            integer {
                description = "Maximum wait in seconds. Required if event_ids is omitted."
                minimum = 1.0
            }
        }
    }
