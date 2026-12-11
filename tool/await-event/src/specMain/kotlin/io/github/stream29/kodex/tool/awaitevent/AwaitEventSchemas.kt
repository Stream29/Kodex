package io.github.stream29.kodex.tool.awaitevent

import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.schema.json.ObjectPropertyBuilder
import kotlinx.schema.json.PropertyBuilder
import kotlinx.schema.json.obj

public val AwaitEventParametersSchema: ObjectPropertyDefinition =
    PropertyBuilder().obj {
        additionalProperties = false
        property("name") {
            required = true
            string {
                description = "Short, specific, single-line waiting intent in the conversation's language. " +
                    "Do not copy arguments, include sensitive literals, or predict the result."
            }
        }
        property("events") {
            required = true
            array {
                minItems = 1
                description = "Any listed event can finish the wait. Do not repeat an event without an ID, " +
                    "a terminal_id, or an agent_id. Specify at most one timeout."
                items {
                    oneOf {
                        obj { eventType("user_message") }
                        obj { eventType("ask_user_answered") }
                        obj { eventType("schedule_triggered") }
                        obj {
                            eventType("terminal_exited")
                            property("terminal_id") {
                                required = true
                                string {
                                    description = "Opaque terminal_id returned by exec_command or ref returned by kodex terminal spawn."
                                }
                            }
                        }
                        obj {
                            eventType("agent_stopped")
                            property("agent_id") {
                                required = true
                                integer {
                                    description = "Kodex Agent ID (covers both Responses and ACP sessions)."
                                    minimum = 0.0
                                    maximum = Int.MAX_VALUE.toDouble()
                                }
                            }
                            property("expected_cache_nonce") {
                                integer { description = "Optional previous cache nonce. Require a stopped Agent on a newer cache epoch." }
                            }
                        }
                        obj {
                            eventType("timeout")
                            property("duration_ms") {
                                required = true
                                integer {
                                    description = "Positive milliseconds from the start of this wait."
                                    minimum = 1.0
                                }
                            }
                        }
                    }
                }
            }.copy(uniqueItems = true)
        }
    }

private fun ObjectPropertyBuilder.eventType(name: String) {
    additionalProperties = false
    property("type") {
        required = true
        string { enum = listOf(name) }
    }
}
