package io.github.stream29.kodex.utils.shellclient

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

@Serializable
public enum class ShellKind {
    @SerialName("sh") Sh,
    @SerialName("bash") Bash,
    @SerialName("zsh") Zsh,
    @SerialName("fish") Fish,
    @SerialName("nu") Nushell,
    @SerialName("powershell") PowerShell,
    @SerialName("cmd") Cmd,
    @SerialName("python") Python,
    @SerialName("node") Node,
}

@Serializable
@JvmInline
public value class ShellName(public val value: String) {
    init {
        require(ShellNamePattern.matches(value)) { "Invalid shell name: $value" }
    }

    override fun toString(): String = value
}

private val ShellNamePattern = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")

@Serializable
public data class AutoDetectedShell(
    public val name: String,
    public val kind: ShellKind,
    public val executable: String,
    public val args: List<String> = emptyList(),
    public val version: String,
)

@Serializable
public data class ResolvedShellSpec(
    public val name: String,
    public val kind: ShellKind,
    public val executable: String,
    public val args: List<String> = emptyList(),
) {
    init {
        ShellName(name)
        require(executable.isNotBlank() && '\u0000' !in executable) { "Shell executable must be nonblank and NUL-free." }
        require(args.none { '\u0000' in it }) { "Shell arguments must not contain NUL." }
    }
}

public fun Shell.toResolvedSpec(): ResolvedShellSpec {
    val kind = when (type) {
        ShellType.Sh -> ShellKind.Sh
        ShellType.Bash -> ShellKind.Bash
        ShellType.Zsh -> ShellKind.Zsh
        ShellType.PowerShell -> ShellKind.PowerShell
        ShellType.Cmd -> ShellKind.Cmd
    }
    return ResolvedShellSpec(kind.name.lowercase(), kind, path.toString())
}

/** Tickets display the requested name and original input. Only the direct launch goes to the daemon. */
public data class LoweredShellLaunch(
    public val displayShellName: String,
    public val directShell: ResolvedShellSpec,
    public val command: String,
    public val extraEnv: Map<String, String> = emptyMap(),
)
