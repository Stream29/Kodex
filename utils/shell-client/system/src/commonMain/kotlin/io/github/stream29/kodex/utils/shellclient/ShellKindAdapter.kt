package io.github.stream29.kodex.utils.shellclient

import kotlin.io.encoding.Base64

public actual fun ResolvedShellSpec.inlineCommandArguments(
    command: String,
    login: Boolean,
): List<String> =
    args + ShellKindAdapter(kind).inlineArguments(
        command = command,
        login = login,
        windows = shellHostPlatform == ShellHostPlatform.Windows,
    )

internal sealed interface DirectExecPlan {
    data class Arguments(val argv: List<String>) : DirectExecPlan
    data class Script(
        val extension: String,
        val contents: String,
        val arguments: (path: String) -> List<String>,
    ) : DirectExecPlan
}

internal class ShellKindAdapter(private val kind: ShellKind) {
    fun inlineArguments(command: String, login: Boolean, windows: Boolean = false): List<String> {
        require('\u0000' !in command) { "Shell command must not contain NUL." }
        return when (kind) {
            ShellKind.Sh, ShellKind.Bash, ShellKind.Zsh, ShellKind.Fish, ShellKind.Nushell -> {
                val loginFlag = if (kind == ShellKind.Nushell) "--login" else "-l"
                if (login) listOf(loginFlag, "-c", command) else listOf("-c", command)
            }
            ShellKind.PowerShell -> {
                val flags = if (login) emptyList() else listOf("-NoLogo", "-NoProfile")
                flags + listOf("-Command", command)
            }
            ShellKind.Cmd -> listOf("/d", "/s", "/c", command)
            ShellKind.Python -> if (windows) {
                listOf("-u", "-c", pythonRunner("'${Base64.encode(command.encodeToByteArray())}'"))
            } else {
                listOf(
                    "-u",
                    "-c",
                    "import sys;sys.path[:1]=[''];exec(compile(sys.argv.pop(1),'<string>','exec'))",
                    command,
                )
            }
            ShellKind.Node -> listOf("-e", command)
        }
    }

    fun directExecPlan(command: String, login: Boolean, windows: Boolean): DirectExecPlan {
        require('\u0000' !in command) { "Shell command must not contain NUL." }
        val bytes = command.encodeToByteArray()
        val windowsScript = windows && (command.hasLineBreak() || bytes.size > 8_192)
        return when (kind) {
            ShellKind.Sh, ShellKind.Bash, ShellKind.Zsh, ShellKind.Fish, ShellKind.Nushell ->
                DirectExecPlan.Arguments(inlineArguments(command, login, windows))
            ShellKind.PowerShell -> if (windowsScript) {
                val flags = if (login) emptyList() else listOf("-NoLogo", "-NoProfile")
                // Windows PowerShell 5.1 requires BOM for UTF-8 script files.
                DirectExecPlan.Script(".ps1", "\uFEFF$command") { flags + listOf("-File", it) }
            } else {
                DirectExecPlan.Arguments(inlineArguments(command, login, windows))
            }
            ShellKind.Cmd -> if (windowsScript) {
                DirectExecPlan.Script(".cmd", command.normalizeCrlf()) {
                    listOf("/d", "/s", "/c", it)
                }
            } else {
                DirectExecPlan.Arguments(inlineArguments(command, login, windows))
            }
            ShellKind.Python -> if (bytes.size > (if (windows) 8_192 else 65_536)) {
                DirectExecPlan.Script(".py", command) { listOf("-u", "-c", PythonFileRunner, it) }
            } else {
                DirectExecPlan.Arguments(inlineArguments(command, login, windows))
            }
            ShellKind.Node -> if (windowsScript || bytes.size > 65_536) {
                DirectExecPlan.Script(".js", command) { listOf(it) }
            } else {
                DirectExecPlan.Arguments(inlineArguments(command, login, windows))
            }
        }
    }
}

private fun String.hasLineBreak(): Boolean = '\n' in this || '\r' in this

private fun String.normalizeCrlf(): String =
    replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\r\n")

private fun pythonRunner(payload: String): String =
    "import sys,base64;sys.path[:1]=[''];exec(compile(base64.b64decode($payload).decode('utf-8'),'<string>','exec'))"

private const val PythonFileRunner =
    "def _run(opened_path):\n" +
        " with open(opened_path,encoding='utf-8') as source:\n" +
        "  exec(compile(source.read(),'<string>','exec'),globals())\n" +
        "import sys\nsys.path[:1]=['']\n_run(sys.argv.pop(1))"
