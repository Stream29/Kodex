package io.github.stream29.kodex.utils.shellclient

import kotlin.io.encoding.Base64

internal enum class ShellMarker(val prefix: String) {
    Ready("__KODEX_READY_"), Ack("__KODEX_ACK_"), Start("__KODEX_START_");

    fun text(nonce: String): String = prefix + nonce + "__"
}

internal sealed interface DirectExecPlan {
    data class Arguments(val argv: List<String>) : DirectExecPlan
    data class Script(
        val extension: String,
        val contents: String,
        val arguments: (path: String) -> List<String>,
    ) : DirectExecPlan
}

internal class ShellKindAdapter(private val kind: ShellKind) {
    fun openStreamArgs(login: Boolean): List<String> = when (kind) {
        ShellKind.Sh, ShellKind.Bash, ShellKind.Zsh, ShellKind.Fish -> if (login) listOf("-l") else emptyList()
        ShellKind.Nushell -> listOf("-i") + if (login) listOf("--login") else emptyList()
        ShellKind.PowerShell -> listOf("-NoLogo") + if (login) emptyList() else listOf("-NoProfile")
        ShellKind.Cmd -> listOf("/d", "/q")
        ShellKind.Python -> listOf("-u", "-i")
    }

    fun directExecPlan(command: String, login: Boolean, windows: Boolean): DirectExecPlan {
        val bytes = command.encodeToByteArray()
        return when (kind) {
            ShellKind.Sh, ShellKind.Bash, ShellKind.Zsh, ShellKind.Fish, ShellKind.Nushell ->
                DirectExecPlan.Arguments(openStreamArgs(login).filterNot { it == "-i" } + listOf("-c", command))
            ShellKind.PowerShell -> {
                val flags = if (login) emptyList() else listOf("-NoLogo", "-NoProfile")
                if (windows && (command.hasLineBreak() || bytes.size > 8_192)) {
                    // Windows PowerShell 5.1 requires BOM for UTF-8 script files.
                    DirectExecPlan.Script(".ps1", "\uFEFF$command") { flags + listOf("-File", it) }
                } else DirectExecPlan.Arguments(flags + listOf("-Command", command))
            }
            ShellKind.Cmd -> if (windows && (command.hasLineBreak() || bytes.size > 8_192)) {
                DirectExecPlan.Script(".cmd", command.replace("\r\n", "\n").replace("\n", "\r\n")) {
                    listOf("/d", "/s", "/c", it)
                }
            } else DirectExecPlan.Arguments(listOf("/d", "/s", "/c", command))
            ShellKind.Python -> when {
                bytes.size > (if (windows) 8_192 else 65_536) ->
                    DirectExecPlan.Script(".py", command) { listOf("-u", "-c", PythonFileRunner, it) }
                windows -> DirectExecPlan.Arguments(
                    listOf("-u", "-c", pythonRunner("'${Base64.encode(bytes)}'")),
                )
                else -> DirectExecPlan.Arguments(
                    listOf("-u", "-c", "import sys;sys.path[:1]=[''];" +
                        "exec(compile(sys.argv.pop(1),'<string>','exec'))", command),
                )
            }
        }
    }

    fun readyProbe(nonce: String): String = emit(ShellMarker.Ready, nonce) + "\n"

    fun handoffFrame(script: String, targetKind: ShellKind, ackNonce: String): String {
        val sameKind = kind == targetKind
        val ack = emit(ShellMarker.Ack, ackNonce)
        // Parse the whole block before ACK; the next probe belongs to the target reader.
        return when (kind) {
            ShellKind.Sh, ShellKind.Bash, ShellKind.Zsh -> buildString {
                append("{ ").append(ack).append("; {\n").append(script).append("\n}")
                append(if (sameKind) " || exit \$?; }\n" else "; exit \$?; }\n")
            }
            ShellKind.Fish -> "begin; $ack; begin\n$script\nend; " +
                (if (sameKind) "or exit \$status" else "exit \$status") + "; end\n"
            ShellKind.Nushell -> "do --env { $ack\n$script\n" +
                (if (sameKind) "" else "exit \$env.LAST_EXIT_CODE\n") + "}\n"
            ShellKind.PowerShell -> ". { $ack; try {\n$script\n" +
                (if (sameKind) "if (-not \$?) { if (\$LASTEXITCODE) { exit \$LASTEXITCODE }; exit 1 }"
                else "exit \$LASTEXITCODE") + "\n} catch { [Console]::Error.WriteLine(\$_); exit 1 } }\n"
            ShellKind.Cmd -> "${ack.substringBefore('\n')}\n(\n${ack.substringAfter('\n')}\n$script\n" +
                (if (sameKind) "if errorlevel 1 exit\n" else "exit\n") + ")\n"
            ShellKind.Python -> {
                require(sameKind) { "A Python stream can only derive another Python stream." }
                payloadFrame(script) { payload ->
                    val body = """
                        try:
                            exec(compile(__import__('base64').b64decode($payload).decode('utf-8'),'<shell-setup>','exec'),globals())
                        except SystemExit:
                            raise
                        except BaseException:
                            __import__('traceback').print_exc()
                            raise SystemExit(1)
                    """.trimIndent()
                    "$ack; exec(${pythonLiteral(body)})"
                }.text()
            }
        }
    }

    fun execFrame(command: String, startNonce: String): String = executionFrame(command, startNonce).text()

    private fun executionFrame(command: String, startNonce: String): PayloadFrame = payloadFrame(command) { payload ->
        val start = emit(ShellMarker.Start, startNonce)
        when (kind) {
            ShellKind.Sh, ShellKind.Bash, ShellKind.Zsh ->
                """{ $start; _k_dx_script=${'$'}(printf '%s' "$payload" | base64 -d; printf .); eval "${'$'}{_k_dx_script%.}"; exit ${'$'}?; }"""
            ShellKind.Fish ->
                """begin; $start; eval (printf '%s' "$payload" | base64 -d | string collect -N); exit ${'$'}status; end"""
            ShellKind.Nushell ->
                """do { $start; ^nu -c ($payload | decode base64 --binary | decode utf-8); exit ${'$'}env.LAST_EXIT_CODE }"""
            ShellKind.PowerShell ->
                ". { $start; . ([scriptblock]::Create([Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($payload)))); " +
                    "if (\$?) { exit 0 }; if (\$LASTEXITCODE) { exit \$LASTEXITCODE }; exit 1 }"
            ShellKind.Cmd -> cmdExecFrame(start, startNonce)
            ShellKind.Python -> "$start; exec(${pythonLiteral(pythonStreamBody(payload))})"
        }
    }

    /** The payload assignments can be acknowledged independently of the command itself. */
    fun execBatches(command: String, startNonce: String): Sequence<String> {
        val frame = executionFrame(command, startNonce)
        return sequence {
            for (batch in frame.assignments.chunked(2)) yield(batch.joinToString("\n", postfix = "\n"))
            yield(frame.execute + "\n")
        }
    }

    private fun emit(marker: ShellMarker, nonce: String): String {
        require(nonce.isNotEmpty() && nonce.length <= 64 && nonce.all { it in 'a'..'z' || it in '0'..'9' })
        val suffix = nonce + "__"
        val prefix = marker.prefix
        return when (kind) {
            ShellKind.Sh, ShellKind.Bash, ShellKind.Zsh, ShellKind.Fish -> "printf '%s%s\\n' '$prefix' '$suffix'"
            ShellKind.Nushell -> "print ('$prefix' + '$suffix')"
            ShellKind.PowerShell -> "[Console]::WriteLine('$prefix' + '$suffix')"
            ShellKind.Cmd -> "set \"_k_dx_marker=$suffix\"\necho $prefix%_k_dx_marker%"
            ShellKind.Python -> "print('$prefix' + '$suffix',flush=True)"
        }
    }

    private fun payloadFrame(source: String, run: (payload: String) -> String): PayloadFrame {
        val pieces = Base64.encode(source.encodeToByteArray()).chunked(PayloadPieceSize).ifEmpty { listOf("") }
        val assignments = if (kind == ShellKind.Cmd) {
            // cmd has an 8191-character expansion ceiling; append to a file instead.
            listOf("set \"_k_dx_b64=%TEMP%\\kodex-%RANDOM%-%RANDOM%-%RANDOM%.b64\"",
                "set \"_k_dx_src=%_k_dx_b64%.cmd\"") + pieces.mapIndexed { index, piece ->
                "${if (index == 0) ">" else ">>"}\"%_k_dx_b64%\" echo($piece"
            }
        } else {
            pieces.mapIndexed { index, piece ->
                when (kind) {
                    ShellKind.Sh, ShellKind.Bash, ShellKind.Zsh ->
                        "_k_dx_b64=" + if (index == 0) "'$piece'" else "\"\${_k_dx_b64}$piece\""
                    ShellKind.Fish -> if (index == 0) "set _k_dx_b64 '$piece'" else "set _k_dx_b64 \"\$_k_dx_b64$piece\""
                    ShellKind.Nushell -> if (index == 0) "mut _k_dx_b64 = '$piece'" else "\$_k_dx_b64 += '$piece'"
                    ShellKind.PowerShell, ShellKind.Python -> {
                        val variable = if (kind == ShellKind.PowerShell) "\$_k_dx_b64" else "_k_dx_b64"
                        "$variable ${if (index == 0) "=" else "+="} '$piece'"
                    }
                    ShellKind.Cmd -> error("cmd uses a file")
                }
            }
        }
        val payload = when (kind) {
            ShellKind.Sh, ShellKind.Bash, ShellKind.Zsh -> "\$_k_dx_b64"
            ShellKind.Fish, ShellKind.Nushell, ShellKind.PowerShell -> "\$_k_dx_b64"
            ShellKind.Python -> "_k_dx_b64"
            ShellKind.Cmd -> "%_k_dx_b64%"
        }
        return PayloadFrame(assignments, run(payload)).also { frame ->
            check((assignments.asSequence() + frame.execute.lineSequence()).all { it.encodeToByteArray().size + 1 <= 512 })
        }
    }

    private data class PayloadFrame(val assignments: List<String>, val execute: String) {
        fun text(): String = assignments.joinToString("\n", postfix = "\n") + execute + "\n"
    }

    private fun cmdExecFrame(start: String, nonce: String): String =
        """certutil -f -decode "%_k_dx_b64%" "%_k_dx_src%" >nul
            |if errorlevel 1 (del /q "%_k_dx_b64%" "%_k_dx_src%" 2>nul & exit 1)
            |del /q "%_k_dx_b64%"
            |$start
            |cmd /d /q /s /c ""%_k_dx_src%""
            |set "_k_dx_status_$nonce=%errorlevel%"
            |del /q "%_k_dx_src%"
            |exit %_k_dx_status_$nonce%
        """.trimMargin().trimEnd()
}

private const val PayloadPieceSize = 400

private fun String.hasLineBreak(): Boolean = '\n' in this || '\r' in this

private fun pythonRunner(payload: String): String =
    "import sys,base64;sys.path[:1]=[''];exec(compile(base64.b64decode($payload).decode('utf-8'),'<string>','exec'))"

private const val PythonFileRunner =
    "def _run(opened_path):\n" +
        " with open(opened_path,encoding='utf-8') as source:\n" +
        "  exec(compile(source.read(),'<string>','exec'),globals())\n" +
        "import sys\nsys.path[:1]=['']\n_run(sys.argv.pop(1))"

private fun pythonStreamBody(payload: String): String = """
    import sys as _k_dx_sys
    _k_dx_sys.path[:1] = ['']
    try:
        exec(compile(__import__('base64').b64decode($payload).decode('utf-8'),'<string>','exec'),globals())
    except SystemExit:
        raise
    except BaseException:
        __import__('traceback').print_exc()
        raise SystemExit(1)
    raise SystemExit(0)
""".trimIndent()

private fun pythonLiteral(source: String): String =
    "'" + source.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n") + "'"
