package io.github.stream29.kodex.utils.shellclient

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ShellDiscoveryTest {
    @Test
    fun mergeLoginPathDeduplicateSymlinksAndSkipBrokenOrOldPython() = runTest {
        val commands = mutableListOf<List<String>>()
        val environment = mapOf("SHELL" to "/bin/zsh", "PATH" to "/bad:/alias:/old")
        val real = mapOf("/bin/zsh" to "/bin/zsh", "/bad/python3" to "/stub", "/alias/python3" to "/stub",
            "/old/python3" to "/old/python3", "/login/python3" to "/login/python3", "/bin/sh" to "/bin/sh")
        val result = BuiltInShellProbe(ShellHostPlatform.Macos, environment::get, real::get) { argv ->
            commands += argv
            when (argv.first()) {
                "/bin/zsh" -> ProbeResult(0, if ("-l" in argv) "greeting\n_KODEX_PATH=/alias:/login:/login\n" else "zsh 5.9")
                "/bad/python3" -> {
                    delay(5_000)
                    error("timed-out stub was not cancelled")
                }
                "/old/python3" -> ProbeResult(0, "2.7.18")
                "/login/python3" -> ProbeResult(0, "3.13.1")
                "/bin/sh" -> ProbeResult(0, "ok")
                else -> error("Unexpected ${argv.first()}")
            }
        }.discover()
        assertEquals("zsh", result.hostDefaultShell)
        assertEquals("/login/python3", result.shells.single { it.kind == ShellKind.Python }.executable)
        assertEquals(result.shells.size, result.shells.map { it.kind }.distinct().size)
        assertEquals(listOf("/bad/python3", "/old/python3", "/login/python3"),
            commands.map { it.first() }.filter { it.endsWith("/python3") })
        assertEquals(1, commands.count { "-l" in it })
    }

    @Test
    fun windowsFiltersStoreAndWslStubsAndProbesLauncherLast() = runTest {
        val seen = mutableListOf<List<String>>()
        val root = "C:/Windows"
        val store = "C:/Users/me/AppData/Local/Microsoft/WindowsApps"
        val installations = "C:/Tools"
        val paths = mapOf("COMSPEC" to "$root/System32/cmd.exe", "PATH" to "$store;$root/System32;$installations", "SystemRoot" to root)
        val binaries = setOf("$root/System32/cmd.exe", "$root/System32/bash.exe", "$store/python3.exe", "$installations/py.exe")
        val result = BuiltInShellProbe(ShellHostPlatform.Windows, paths::get, { path ->
            path.replace('\\', '/').takeIf { it in binaries }
        }) { argv ->
            seen += argv
            if (argv.first().endsWith("py.exe")) ProbeResult(0, "3.12.0") else ProbeResult(0, "Windows version 11")
        }.discover()
        assertEquals("cmd", result.hostDefaultShell)
        assertEquals(listOf("-3"), result.shells.single { it.kind == ShellKind.Python }.args)
        assertTrue(seen.any { "-3" in it })
        assertFalse(seen.any { it.first().endsWith("python3.exe") || it.first().endsWith("bash.exe") })
    }
}
