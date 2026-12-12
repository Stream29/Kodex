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
public sealed interface ShellLaunchSpec {
    @Serializable
    @SerialName("direct")
    public data class Direct(
        public val executable: String,
        public val args: List<String> = emptyList(),
        public val env: Map<String, String> = emptyMap(),
        public val login: Boolean? = null,
    ) : ShellLaunchSpec {
        init {
            validateShellEnvironment(env)
        }
    }

    @Serializable
    @SerialName("derived")
    public data class Derived(public val base: String, public val script: String) : ShellLaunchSpec {
        init {
            ShellName(base)
        }
    }
}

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
    public val baseKind: ShellKind,
    public val baseExecutable: String,
    public val baseArgs: List<String> = emptyList(),
    public val hops: List<ResolvedShellHop> = emptyList(),
    public val baseEnv: Map<String, String> = emptyMap(),
    public val baseLogin: Boolean? = null,
) {
    init {
        ShellName(name)
        validateShellEnvironment(baseEnv)
        require(hops.size <= 16) { "A shell may have at most 16 derived hops." }
        var previous = baseKind
        for (hop in hops) {
            require(previous != ShellKind.Python || hop.targetKind == ShellKind.Python) {
                "A Python stream can only derive another Python stream."
            }
            previous = hop.targetKind
        }
        require(previous == kind) { "The final hop must match the resolved shell kind." }
    }
}

@Serializable
public data class ResolvedShellHop(public val targetKind: ShellKind, public val script: String)

public fun Shell.toResolvedSpec(login: Boolean = false): ResolvedShellSpec {
    val kind = when (type) {
        ShellType.Sh -> ShellKind.Sh
        ShellType.Bash -> ShellKind.Bash
        ShellType.Zsh -> ShellKind.Zsh
        ShellType.PowerShell -> ShellKind.PowerShell
        ShellType.Cmd -> ShellKind.Cmd
    }
    return ResolvedShellSpec(kind.name.lowercase(), kind, kind, path.toString(), baseLogin = login)
}

private fun validateShellEnvironment(environment: Map<String, String>) {
    require(environment.keys.none { it.startsWith("KODEX_", ignoreCase = true) || it.startsWith("_KODEX_", ignoreCase = true) }) {
        "Shell definitions cannot override KODEX_ or _KODEX_ environment variables."
    }
}
