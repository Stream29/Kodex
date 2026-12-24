package io.github.stream29.kodex.mcp.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.validateMcpConfigurationUpdate
import kotlin.test.assertEquals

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
}
