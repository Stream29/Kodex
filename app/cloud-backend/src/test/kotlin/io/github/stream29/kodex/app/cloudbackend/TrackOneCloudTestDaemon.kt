package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.clientagent.ClientAgentConfig
import io.github.stream29.kodex.clientagent.ClientAgentDaemon
import io.github.stream29.kodex.clientagent.ClientAgentExecutor
import io.github.stream29.kodex.clientagent.ClientAgentSessionState
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/** Real control transport with a virtual execution environment; no host directory or shell. */
internal suspend fun <R> withTrackOneCloudTestDaemon(
    backendUrl: String,
    handle: CloudBackendHandle?,
    daemonId: EnvironmentId,
    token: String,
    acceptsDirectory: (String) -> Boolean = { it.startsWith("/") },
    httpClient: HttpClient? = null,
    handleOperation: suspend (EnvironmentOperation) -> EnvironmentOperationResult? = { null },
    block: suspend CoroutineScope.() -> R,
): R = coroutineScope {
    val executor = object : ClientAgentExecutor {
        override suspend fun execute(
            callId: ExecutionCallId,
            agentId: AgentId?,
            operation: EnvironmentOperation,
            injectedEnv: Map<String, String>,
        ): EnvironmentOperationResult = handleOperation(operation) ?: when (operation) {
            is EnvironmentOperation.ValidateDirectory -> {
                val accepted = acceptsDirectory(operation.path)
                EnvironmentOperationResult.DirectoryValidation(accepted, operation.path.takeIf { accepted })
            }
            is EnvironmentOperation.ScanEnvironmentContext -> {
                check(acceptsDirectory(operation.workingDirectory))
                EnvironmentOperationResult.EnvironmentContextScanned(operation.workingDirectory, emptyList())
            }
            else -> error("Unexpected daemon operation: $operation")
        }

        override val terminalOutputPushes = emptyFlow<io.github.stream29.kodex.env.protocol.EnvironmentControlFrame.TerminalOutputPush>()
        override val terminalExitPushes = emptyFlow<io.github.stream29.kodex.env.protocol.EnvironmentControlFrame.TerminalExitedPush>()
        override suspend fun cancelCall(callId: ExecutionCallId): Unit = Unit
        override suspend fun cleanupDisconnected(): Unit = Unit
        override fun close(): Unit = Unit
    }
    val daemon = ClientAgentDaemon(
        config = ClientAgentConfig(
            backendUrl = backendUrl,
            environmentId = daemonId,
            token = token,
            displayName = "Cloud test daemon ${daemonId.value}",
            expectedBackendInstanceId = handle?.backendInstanceId,
            allowInsecureLoopback = backendUrl.startsWith("http://"),
        ),
        executor = executor,
        httpClient = httpClient,
    )
    try {
        daemon.start()
        withTimeout(15.seconds) {
            val state = daemon.state.first { it is ClientAgentSessionState.Connected || it is ClientAgentSessionState.Rejected }
            check(state is ClientAgentSessionState.Connected) { "Fixture daemon $daemonId could not connect: $state" }
            handle?.environmentHub?.environments?.first { descriptors ->
                descriptors.any { it.environmentId == daemonId && it.status == EnvironmentStatus.Online }
            }
        }
        block()
    } finally {
        withContext(NonCancellable) {
            daemon.shutdown()
            executor.close()
        }
    }
}
