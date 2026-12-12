package io.github.stream29.kodex.cli.history

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds

val historyFormattingTest by testSuite {
    test("elapsed display rounds ties away from zero and preserves infinity") {
        assertEquals(" +1ms", 500.microseconds.historyElapsedSuffix())
        assertEquals(" +-1ms", (-500).microseconds.historyElapsedSuffix())
        assertEquals(" +2ms", 1_500.microseconds.historyElapsedSuffix())
        assertEquals(" +-2ms", (-1_500).microseconds.historyElapsedSuffix())
        assertEquals(" +Infinity", Duration.INFINITE.historyElapsedSuffix())
    }
    test("recorded command context omits known defaults but preserves explicit zero and whitespace") {
        assertEquals("spawn_terminal; timeout=10 seconds", SpawnTerminalArguments("pwd", name = "Check cwd", timeout = 10).expandedCommandContext())
        assertEquals(
            "spawn_terminal; cwd= ; timeout=0 seconds; notify_on_exit=false; max_output_tokens=42",
            SpawnTerminalArguments(
                cmd = "pwd",
                name = "Check cwd",
                timeout = 0,
                notifyOnExit = false,
                workdir = " ",
                maxOutputTokens = 42,
            ).expandedCommandContext(),
        )
        assertEquals("tool; zero=0; false=false; empty=", compactToolLine("tool", "zero" to 0, "false" to false, "empty" to "", "absent" to null))
    }
}
