package io.github.stream29.kodex.utils.shellclient

import io.github.stream29.kodex.utils.processclient.ProcessClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel

internal actual class PlatformShellClient actual constructor(
    scope: CoroutineScope,
) : CoroutineScope by scope, AutoCloseable {
    private val processClient = scope.ProcessClient()

    actual suspend fun start(
        command: RawProcessCommand,
        sessionParent: CoroutineScope,
        scriptObservation: ShellScriptObservation?,
    ): ProcessSession =
        this@PlatformShellClient.acquireShellSession(
            dispatcher = Dispatchers.IO,
            pipe = !command.tty,
            sessionParent = sessionParent,
        ) { sessionScope, sessionJob, awaitHandoff ->
            this@PlatformShellClient.requireOpen()
            if (command.tty) throw ProcessException("PTY execution is only supported by the native daemon.")
            startPipeProcess(processClient, command, awaitHandoff, sessionScope, sessionJob, scriptObservation)
        }

    actual override fun close() {
        cancel()
    }
}
