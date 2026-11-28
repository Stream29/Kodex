package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.processclient.ProcessClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import java.io.File

internal actual class PlatformShellClient actual constructor(
    scope: CoroutineScope,
) :
    CoroutineScope by scope,
    ShellClient {
    private val processClient = scope.ProcessClient()

    actual override suspend fun start(command: ShellProcessCommand): ProcessSession =
        this@PlatformShellClient.acquireShellSession(Dispatchers.IO) {
            this@PlatformShellClient.requireOpen()
            if (command.command.isBlank()) throw ProcessException("Process command must not be blank.")
            val baseInvocation = command.shell.jvmInvocation(command.command, command.login)
            val invocation = if (command.tty) {
                baseInvocation.withPosixPtyIfAvailable()
            } else {
                baseInvocation
            }
            this@PlatformShellClient.startPipeProcess(
                client = processClient,
                invocation = invocation,
                command = command,
            )
        }

    actual override fun close() {
        cancel()
    }
}

private fun ShellInvocation.withPosixPtyIfAvailable(): ShellInvocation {
    val scriptBinary = File(PosixScriptPath)
    if (!scriptBinary.isFile) return this
    return when (shellHostPlatform) {
        ShellHostPlatform.Linux -> {
            val execArgs = buildList(argumentsBeforeCommand.size + 2) {
                add(executable)
                addAll(argumentsBeforeCommand)
                add(command)
            }.joinToString(separator = " ") { it.posixSingleQuote() }
            ShellInvocation(
                executable = PosixScriptPath,
                argumentsBeforeCommand = listOf("-q", "-e", "-c", "exec $execArgs"),
                command = "/dev/null",
            )
        }

        ShellHostPlatform.Macos -> ShellInvocation(
            executable = PosixScriptPath,
            argumentsBeforeCommand = buildList(argumentsBeforeCommand.size + 3) {
                add("-q")
                add("/dev/null")
                add(executable)
                addAll(argumentsBeforeCommand)
            },
            command = command,
        )

        ShellHostPlatform.Windows -> this
    }
}

private fun String.posixSingleQuote(): String =
    "'" + replace("'", "'\\''") + "'"

private const val PosixScriptPath: String = "/usr/bin/script"
