package io.github.stream29.kodex.utils.shellclient

/** Probed built-in shells in deterministic order, with a default drawn from the same list. */
public data class HostShellDiscovery(
    public val shells: List<AutoDetectedShell>,
    public val hostDefaultShell: String?,
)

/** Discovers usable host shells without retaining any running probe processes. */
public expect suspend fun discoverHostShells(): HostShellDiscovery
