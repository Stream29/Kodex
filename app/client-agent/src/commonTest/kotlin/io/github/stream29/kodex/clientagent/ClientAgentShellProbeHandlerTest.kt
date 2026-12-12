package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import io.github.stream29.kodex.utils.shellclient.HostShellDiscovery
import io.github.stream29.kodex.utils.shellclient.ShellKind
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ClientAgentShellProbeHandlerTest {
    @Test
    fun handleProbeShellsMapsDiscoveredShellsAndHostDefault() = runTest {
        val shells = listOf(
            AutoDetectedShell(
                name = "zsh",
                kind = ShellKind.Zsh,
                executable = "/bin/zsh",
                version = "5.9",
            ),
            AutoDetectedShell(
                name = "python",
                kind = ShellKind.Python,
                executable = "/usr/bin/python3",
                version = "3.12.1",
            ),
        )
        val result = handleProbeShells {
            HostShellDiscovery(shells = shells, hostDefaultShell = "zsh")
        }
        assertEquals(
            EnvironmentOperationResult.ShellsProbed(
                discoveredShells = shells,
                hostDefaultShell = "zsh",
            ),
            result,
        )
    }

    @Test
    fun handleProbeShellsPreservesEmptyDiscovery() = runTest {
        val result = handleProbeShells {
            HostShellDiscovery(shells = emptyList(), hostDefaultShell = null)
        }
        assertEquals(emptyList(), result.discoveredShells)
        assertNull(result.hostDefaultShell)
    }
}
