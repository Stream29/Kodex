package io.github.stream29.kodex.mcp.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.ReservedMcpServerNames
import io.github.stream29.kodex.mcp.contract.validateMcpConfigurationUpdate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val mcpRouteAdmissionTest by testSuite {
    test("environment admission runs for new stdio bindings and rebindings only") {
        val old = McpServerConfiguration.Stdio("offline", "dev")
        val changed = mutableListOf<String>()
        validateMcpConfigurationUpdate(
            mapOf("metadata" to old, "rebound" to old, "deleted" to old),
            mapOf(
                "metadata" to old.copy(description = "new", enabled = false, command = "other"),
                "rebound" to old.copy(environmentId = "new-dev"),
                "added" to old,
            ),
        ) { changed += it }
        assertEquals(
            mapOf("dev" to 1, "new-dev" to 1),
            changed.groupingBy { it }.eachCount(),
        )
    }

    test("added keys must be trimmed and mountable while legacy keys remain editable and removable") {
        val http = McpServerConfiguration.StreamableHttp("https://example.test/mcp")
        val reservedSample = ReservedMcpServerNames.first()
        val legacy = mapOf(
            " foo " to http,
            "-demo" to http,
            "a\u0000b" to http,
            reservedSample to http,
        )

        // Startup self-check, in-place edits, deletions, and unrelated additions keep legacy keys valid.
        validateMcpConfigurationUpdate(legacy, legacy)
        validateMcpConfigurationUpdate(
            legacy,
            legacy.mapValues { (_, config) -> config.copy(description = "edited", enabled = false) },
        )
        validateMcpConfigurationUpdate(legacy, legacy - " foo " - "-demo")
        validateMcpConfigurationUpdate(
            legacy,
            legacy + mapOf(
                "agent list" to http,
                "@a=b" to http,
                "+a=b" to http,
                "/a=b" to http,
                "a=b" to http,
                "文档" to http,
                reservedSample.uppercase() to http,
            ),
        )

        // Trim uniqueness still spans the entire map including legacy keys.
        assertFailsWith<IllegalArgumentException> {
            validateMcpConfigurationUpdate(legacy, legacy + ("foo" to http))
        }
        assertFailsWith<IllegalArgumentException> {
            validateMcpConfigurationUpdate(mapOf("a" to http), mapOf("a" to http, " a " to http))
        }

        // Newly added or re-added keys must already equal their trimmed form and be mountable.
        val invalidAdditions = listOf("", "   ", " foo ", "foo ", " foo", "-", "-demo", "a\u0000b") + ReservedMcpServerNames
        for (invalid in invalidAdditions) {
            assertFailsWith<IllegalArgumentException>("Expected rejection for added key '$invalid'") {
                validateMcpConfigurationUpdate(emptyMap(), mapOf(invalid to http))
            }
        }
        // Delete-then-re-add rejects a previously allowed legacy key.
        assertFailsWith<IllegalArgumentException> {
            validateMcpConfigurationUpdate(legacy - " foo ", legacy)
        }
    }
}
