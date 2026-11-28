package io.github.stream29.kodex.tool.unifiedexec

import io.github.stream29.kodex.utils.shellclient.ProcessException
import io.github.stream29.kodex.utils.shellclient.ProcessSession
import io.github.stream29.kodex.utils.shellclient.ShellClient
import io.github.stream29.kodex.utils.shellclient.ShellProcessCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.coroutines.CoroutineContext

internal actual fun CoroutineScope.defaultSystemShellClient(): ShellClient {
    val job = SupervisorJob(coroutineContext[kotlinx.coroutines.Job])
    val clientContext: CoroutineContext = coroutineContext + job
    return object : ShellClient {
        override val coroutineContext: CoroutineContext = clientContext

        override suspend fun start(command: ShellProcessCommand): ProcessSession {
            throw ProcessException("Default system ShellClient is not wired on JVM; inject an explicit ShellClient.")
        }

        override fun close() {
            cancel()
        }
    }
}
