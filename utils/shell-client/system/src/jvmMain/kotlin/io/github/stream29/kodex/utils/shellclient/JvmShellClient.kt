package io.github.stream29.kodex.utils.shellclient

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel

internal actual class PlatformShellClient actual constructor(
    scope: CoroutineScope,
) : CoroutineScope by scope, AutoCloseable {
    actual suspend fun start(
        command: RawProcessCommand,
        operand: String?,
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
            startPipeProcess(this@PlatformShellClient, command, operand, awaitHandoff, sessionScope, sessionJob, scriptObservation)
        }

    actual override fun close() {
        cancel()
    }
}
