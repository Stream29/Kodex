package io.github.stream29.kodex.tool.spawnterminal

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

private const val SpawnTerminalToolName: String = SpawnTerminalTools.Name

val spawnTerminalContractConstantsTest by testSuite {
    test("tool name, limits, and environment names remain compile-time constants") {
        assertEquals("spawn_terminal", SpawnTerminalToolName)
        assertEquals(10_000L, SpawnTerminalDefaultMaxOutputTokens)
        assertEquals(600_000L, SpawnTerminalCompletedSessionRetentionMillis)
        assertEquals(250L, SpawnTerminalMinimumYieldTimeMillis)
        assertEquals(10_000L, SpawnTerminalWindowsMinimumYieldTimeMillis)
        assertEquals(600_000L, SpawnTerminalMaximumYieldTimeMillis)
        assertEquals(1_024 * 1_024, SpawnTerminalMaximumOutputByteCount)
        assertEquals("KODEX_AGENT_ID", KodexAgentIdEnvironmentVariable)
        assertEquals("KODEX_INVOCATION_ID", KodexInvocationIdEnvironmentVariable)
        assertEquals("KODEX_HOME", KodexHomeEnvironmentVariable)
    }
}
