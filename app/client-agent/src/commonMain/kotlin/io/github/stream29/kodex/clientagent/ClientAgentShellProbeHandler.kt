package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.utils.shellclient.HostShellDiscovery
import io.github.stream29.kodex.utils.shellclient.discoverHostShells

/**
 * Executes an on-demand built-in shell probe on the host environment and converts the discovery
 * result into a wire-level [EnvironmentOperationResult.ShellsProbed] payload.
 */
internal suspend fun handleProbeShells(
    probe: suspend () -> HostShellDiscovery = ::discoverHostShells,
): EnvironmentOperationResult.ShellsProbed {
    val discovery = probe()
    return EnvironmentOperationResult.ShellsProbed(
        discoveredShells = discovery.shells,
        hostDefaultShell = discovery.hostDefaultShell,
    )
}
