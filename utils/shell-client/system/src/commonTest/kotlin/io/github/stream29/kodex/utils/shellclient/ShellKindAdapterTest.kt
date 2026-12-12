package io.github.stream29.kodex.utils.shellclient

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ShellKindAdapterTest {
    @Test
    fun allKindsHaveBoundedSplitTokenFramesAndDirectPlans() {
        val nonce = "0123456789abcdef".repeat(4)
        val script = "echo('多行 ✓')\n".repeat(8_000)
        val login = listOf("-l", "-l", "-l", "-l", "--login", "-NoLogo", "/d", "-i")
        for ((index, kind) in ShellKind.entries.withIndex()) {
            val adapter = ShellKindAdapter(kind)
            assertTrue(login[index] in adapter.openStreamArgs(true), kind.toString())
            assertIs<DirectExecPlan.Arguments>(adapter.directExecPlan("small", false, false))
            val ready = adapter.readyProbe(nonce)
            val ack = adapter.handoffFrame("script", kind, nonce)
            val exec = adapter.execFrame(script, nonce)
            for (frame in listOf(ready, ack, exec)) {
                for (marker in ShellMarker.entries) assertFalse(marker.text(nonce) in frame, "$kind $marker")
                assertTrue(frame.splitToSequence('\n').all { it.encodeToByteArray().size + 1 <= 512 }, kind.toString())
            }
        }
    }

    @Test
    fun directPlanUsesPrivateScriptOnlyBeyondPlatformLimits() {
        val python = ShellKindAdapter(ShellKind.Python)
        assertIs<DirectExecPlan.Arguments>(python.directExecPlan("x".repeat(65_536), false, false))
        val fallback = assertIs<DirectExecPlan.Script>(python.directExecPlan("x".repeat(65_537), false, false))
        assertEquals(".py", fallback.extension)
        assertEquals("a b.py", fallback.arguments("a b.py").last())
        val windows = assertIs<DirectExecPlan.Arguments>(python.directExecPlan("print('你好')\n", false, true))
        assertTrue(windows.argv.all { arg -> arg.all { it.code < 128 && it != '\n' } })
        assertIs<DirectExecPlan.Script>(python.directExecPlan("x".repeat(8_193), false, true))
        for (kind in listOf(ShellKind.PowerShell, ShellKind.Cmd)) {
            assertIs<DirectExecPlan.Script>(ShellKindAdapter(kind).directExecPlan("one\ntwo", false, true))
        }
    }

    @Test
    fun shellDefinitionsCannotOverrideReservedEnvironment() {
        for (name in listOf("KODEX_", "_KODEX_", "kodex_token", "_kOdEx_token")) {
            assertFailsWith<IllegalArgumentException> { ShellLaunchSpec.Direct("bash", env = mapOf(name to "value")) }
        }
        ShellLaunchSpec.Direct("bash", env = mapOf("MY_KODEX_TOKEN" to "value"))
        RawProcessCommand("bash", environment = mapOf("KODEX_INJECTED" to "value"))
    }
}
