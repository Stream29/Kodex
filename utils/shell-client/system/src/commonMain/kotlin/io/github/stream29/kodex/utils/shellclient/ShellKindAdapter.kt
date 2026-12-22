package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.osenvironment.WindowsProcessEncodingApi
import io.github.stream29.kodex.utils.osenvironment.windowsProcessPath
import kotlin.io.encoding.Base64

internal data class ShellCommandParts(
    val flags: List<String>,
    val operand: String,
    val usesWindowsCmdTail: Boolean = false,
)

internal sealed interface ShellExecutionPlan {
    data class Inline(val parts: ShellCommandParts) : ShellExecutionPlan
    data class Script(
        val extension: String,
        val contents: String,
        val flags: List<String>,
        val usesWindowsCmdTail: Boolean = false,
    ) : ShellExecutionPlan
}

internal fun isPlainWindowsCmd(shell: ResolvedShellSpec, windows: Boolean): Boolean {
    if (!windows || shell.kind != ShellKind.Cmd || shell.args.isNotEmpty()) return false
    val baseName = shell.executable.substringAfterLast('/').substringAfterLast('\\').lowercase()
    return baseName == "cmd" || baseName == "cmd.exe"
}

internal fun inlineShellParts(
    shell: ResolvedShellSpec,
    command: String,
    login: Boolean,
): ShellCommandParts {
    val windows = shellHostPlatform == ShellHostPlatform.Windows
    return ShellKindAdapter(shell.kind).inlineParts(
        command = command,
        login = login,
        windows = windows,
        usesWindowsCmdTail = isPlainWindowsCmd(shell, windows),
    )
}

@OptIn(WindowsProcessEncodingApi::class)
internal fun formatWindowsCmdTail(value: String, isScript: Boolean): String =
    if (isScript) "\"\"${value.windowsProcessPath()}\"\"" else "\"$value\""

internal class ShellKindAdapter(private val kind: ShellKind) {
    fun inlineParts(
        command: String,
        login: Boolean,
        windows: Boolean = false,
        usesWindowsCmdTail: Boolean = false,
    ): ShellCommandParts {
        require('\u0000' !in command) { "Shell command must not contain NUL." }
        return when (kind) {
            ShellKind.Sh, ShellKind.Bash, ShellKind.Zsh, ShellKind.Fish, ShellKind.Nushell -> {
                val loginFlag = if (kind == ShellKind.Nushell) "--login" else "-l"
                ShellCommandParts(
                    flags = if (login) listOf(loginFlag, "-c") else listOf("-c"),
                    operand = command,
                )
            }
            ShellKind.PowerShell -> {
                val flags = if (login) emptyList() else listOf("-NoLogo", "-NoProfile")
                ShellCommandParts(flags = flags + "-Command", operand = command)
            }
            ShellKind.Cmd -> ShellCommandParts(
                flags = listOf("/d", "/s", "/c"),
                operand = command,
                usesWindowsCmdTail = usesWindowsCmdTail,
            )
            ShellKind.Python -> if (windows) {
                ShellCommandParts(
                    flags = listOf("-u", "-c"),
                    operand = pythonRunner("'${Base64.encode(command.encodeToByteArray())}'"),
                )
            } else {
                ShellCommandParts(
                    flags = listOf(
                        "-u",
                        "-c",
                        "import sys;sys.path[:1]=[''];exec(compile(sys.argv.pop(1),'<string>','exec'))",
                    ),
                    operand = command,
                )
            }
            ShellKind.Node -> ShellCommandParts(flags = listOf("-e"), operand = command)
        }
    }

    fun executionPlan(
        command: String,
        login: Boolean,
        windows: Boolean,
        usesWindowsCmdTail: Boolean = false,
    ): ShellExecutionPlan {
        require('\u0000' !in command) { "Shell command must not contain NUL." }
        val bytes = command.encodeToByteArray()
        val windowsScript = windows && (command.hasLineBreak() || bytes.size > 8_192)
        return when (kind) {
            ShellKind.Sh, ShellKind.Bash, ShellKind.Zsh, ShellKind.Fish, ShellKind.Nushell ->
                ShellExecutionPlan.Inline(inlineParts(command, login, windows))
            ShellKind.PowerShell -> if (windowsScript) {
                val flags = if (login) emptyList() else listOf("-NoLogo", "-NoProfile")
                // Windows PowerShell 5.1 requires BOM for UTF-8 script files.
                ShellExecutionPlan.Script(".ps1", "\uFEFF$command", flags + "-File")
            } else {
                ShellExecutionPlan.Inline(inlineParts(command, login, windows))
            }
            ShellKind.Cmd -> if (windowsScript) {
                ShellExecutionPlan.Script(
                    extension = ".cmd",
                    contents = command.normalizeCrlf(),
                    flags = listOf("/d", "/s", "/c"),
                    usesWindowsCmdTail = usesWindowsCmdTail,
                )
            } else {
                ShellExecutionPlan.Inline(inlineParts(command, login, windows, usesWindowsCmdTail))
            }
            ShellKind.Python -> if (bytes.size > (if (windows) 8_192 else 65_536)) {
                ShellExecutionPlan.Script(".py", command, listOf("-u", "-c", PythonFileRunner))
            } else {
                ShellExecutionPlan.Inline(inlineParts(command, login, windows))
            }
            ShellKind.Node -> if (windowsScript || bytes.size > 65_536) {
                ShellExecutionPlan.Script(".js", command, emptyList())
            } else {
                ShellExecutionPlan.Inline(inlineParts(command, login, windows))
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
