package io.github.stream29.kodex.cli.contract

import io.github.stream29.kodex.mcp.contract.ReservedMcpServerNames
import kotlin.test.Test
import kotlin.test.assertEquals

class McpReservedNamesTest {
    @Test
    fun wasmFacingReservedNamesExactlyMatchTheSharedCliTree() {
        assertEquals(CliContract.reservedTopLevelNames, ReservedMcpServerNames)
    }
}
