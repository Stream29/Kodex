package io.github.stream29.kodex.utils.shellclient

/** Probed built-in shells in deterministic order, with a default drawn from the same list. */
public data class HostShellDiscovery(
    public val shells: List<AutoDetectedShell>,
    public val hostDefaultShell: String?,
)

/** Discovers usable host shells without retaining any running probe processes. */
public expect suspend fun discoverHostShells(): HostShellDiscovery

/**
 * Resolves the host's default command shell via synchronous filesystem checks on the I/O
 * dispatcher, without spawning any probe subprocesses.
 *
 * On POSIX hosts, `$SHELL` is adopted only when it refers to an executable `sh`, `bash`, or `zsh`
 * binary; otherwise host fallback order is tried (`zsh`, `bash`, `sh` on macOS; `bash`, `zsh`,
 * `sh` on Linux) before falling back to `/bin/sh`. On Windows hosts, PowerShell (`pwsh.exe`,
 * `powershell.exe`) is preferred over `cmd.exe` (preferring `COMSPEC` when it targets `cmd`),
 * before falling back to `cmd.exe`.
 *
 * @throws kotlinx.coroutines.CancellationException when the calling coroutine is cancelled.
 */
public expect suspend fun resolveDefaultHostCommandShell(): ResolvedShellSpec

/**
 * Builds the inline argv sequence ([ResolvedShellSpec.args] followed by shell-specific inline
 * flags and [command]) without creating temporary script files.
 *
 * @throws IllegalArgumentException when [command] contains a NUL character.
 */
public expect fun ResolvedShellSpec.inlineCommandArguments(
    command: String,
    login: Boolean = false,
): List<String>
