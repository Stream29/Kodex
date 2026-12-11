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
        property("timeout") {
            required = true
            integer {
                description = "Maximum wait in seconds."
                minimum = 1.0
            }
        }
    }
