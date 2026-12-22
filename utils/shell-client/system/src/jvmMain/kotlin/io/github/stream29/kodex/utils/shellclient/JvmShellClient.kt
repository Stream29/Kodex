package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.processclient.ProcessClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel

internal actual class PlatformShellClient actual constructor(
    scope: CoroutineScope,
) : CoroutineScope by scope, AutoCloseable {
    private val processClient = scope.ProcessClient()

    actual suspend fun start(command: RawProcessCommand): ProcessSession =
        this@PlatformShellClient.acquireShellSession(Dispatchers.IO, pipe = !command.tty) { awaitHandoff ->
            this@PlatformShellClient.requireOpen()
            if (command.tty) throw ProcessException("PTY execution is only supported by the native daemon.")
            startPipeProcess(processClient, command, awaitHandoff)
        }

    actual override fun close() {
        cancel()
    }
}
