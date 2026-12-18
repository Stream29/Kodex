package io.github.stream29.kodex.utils.shellclient

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.io.files.Path
import kotlin.test.assertEquals

val builtInShellProbeTest by testSuite {
    for (name in listOf("node", "nodejs")) {
        test("discovers $name on PATH as node and reads its version") {
            val executable = Path("/tools", name).toString()
            val probe = BuiltInShellProbe(
                platform = ShellHostPlatform.Linux,
                environment = mapOf("PATH" to "/tools")::get,
                realPath = { it.takeIf { path -> path == executable } },
            ) { argv ->
                assertEquals(listOf(executable, "--version"), argv)
                ProbeResult(0, "\nv22.14.0\r\n")
            }
            assertEquals(
                AutoDetectedShell("node", ShellKind.Node, executable, version = "v22.14.0"),
                probe.discover().shells.single(),
            )
        }
    }

    test("node in SHELL never receives login flags when discovering PATH") {
        val node = "/custom/node"
        val bash = "/bin/bash"
        val probe = BuiltInShellProbe(
            platform = ShellHostPlatform.Linux,
            environment = mapOf("SHELL" to node)::get,
            realPath = { it.takeIf { path -> path == node || path == bash } },
        ) { argv ->
            when (argv.first()) {
                node -> {
                    assertEquals(listOf(node, "--version"), argv)
                    ProbeResult(0, "v22.14.0")
                }
                bash -> if (argv[1] == "--version") ProbeResult(0, "bash 5") else {
                    assertEquals(listOf("-l", "-c"), argv.slice(1..2))
                    ProbeResult(0, "_KODEX_PATH=/bin")
                }
                else -> error("Unexpected probe $argv")
            }
        }
        assertEquals(ShellKind.Node, probe.discover().shells.single { it.executable == node }.kind)
    }
}
