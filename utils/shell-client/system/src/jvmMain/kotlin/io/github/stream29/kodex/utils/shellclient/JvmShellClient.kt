package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.processclient.ProcessClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel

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
            if (command.tty) throw ProcessException("PTY execution is only supported by the native daemon.")
            this@PlatformShellClient.startPipeProcess(
                client = processClient,
                invocation = command.shell.jvmInvocation(command.command, command.login),
                command = command,
            )
        }

    actual override fun close() {
        cancel()
    }
}
