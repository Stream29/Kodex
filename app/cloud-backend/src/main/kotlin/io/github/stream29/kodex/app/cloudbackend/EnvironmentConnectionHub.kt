@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpShellCommandResult
import io.github.stream29.kodex.acp.backend.AcpShellExecutionResult
import io.github.stream29.kodex.acp.backend.AcpUsageProbePort
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.StdioMcpDispatchAdmission
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.shell.ShellCatalogService
import io.github.stream29.kodex.shell.withDetectedShells
import io.github.stream29.kodex.terminal.TerminalStore
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.mcp.impl.EnvironmentStdioMcpControl
import io.github.stream29.kodex.mcp.impl.StdioMcpDirectory
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.environment.host.EnvironmentAuthPort
import io.github.stream29.kodex.environment.host.EnvironmentChannel
import io.github.stream29.kodex.environment.host.EnvironmentDiagnostics
import io.github.stream29.kodex.environment.host.EnvironmentEnvInjector
import io.github.stream29.kodex.environment.host.EnvironmentHubConfig
import io.github.stream29.kodex.environment.host.InjectedEnvironment
import io.github.stream29.kodex.environment.host.OnEnvironmentRevoked
import io.github.stream29.kodex.environment.host.OnShellsDiscovered
import io.github.stream29.kodex.utils.redis.RedisBoundedByteStream
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext

/** Cloud resources shared by the live environment channel, terminal catalog and ACP workers. */
public class EnvironmentConnectionHub(
    private val tokenStore: PostgresDeviceTokenStore,
    internal val config: EnvironmentHubConfig = EnvironmentHubConfig(),
    internal val backendUrlProvider: () -> String = { "" },
    internal val clock: Clock = Clock.System,
    public val agentCliRegistry: AgentCliCredentialRegistry,
    internal val redis: SharedRedisClient,
    internal val bus: RedisPubSubBus,
    internal val namespace: String,
    internal val replicaId: String,
) {
    private val job = SupervisorJob()
    private val auth = CloudEnvironmentAuth(redis, tokenStore, namespace)
    internal val owners = RedisEnvironmentOwnerDirectory(bus, redis, namespace, config.deadTimeoutMillis)
    internal val acp = RedisAcpBridges(this, CoroutineScope(Dispatchers.Default + job), redis, bus, namespace, replicaId)
    internal val shellCatalog = ShellCatalogService(tokenStore.shells, shellProbe { this })
    private val stateLock = Any()
    internal val stdioMcp: EnvironmentStdioMcpControl = EnvironmentStdioMcpControl(
        stateLock = stateLock,
        transport = ::dispatchStdio,
        directory = StdioMcpDirectory(RedisStdioMcpStore(this)),
    )

    private suspend fun dispatchStdio(
        id: EnvironmentId, operation: EnvironmentOperation, admission: StdioMcpDispatchAdmission,
    ): RemoteCallState = channel.dispatchCall(id, operation, stdioAdmission = admission)
    public val channel: EnvironmentChannel = EnvironmentChannel(
        stateLock = stateLock,
        onStdioConnected = stdioMcp::connectedLocked,
        onStdioDisconnected = stdioMcp::disconnectedLocked,
        onStdioState = stdioMcp::accept,
        admitStdio = stdioMcp::admitsLocked,
        store = tokenStore.environments,
        auth = auth,
        injector = CloudEnvironmentInjector(agentCliRegistry, config, backendUrlProvider, auth),
        onShellsDiscovered = OnShellsDiscovered { id, shells, default ->
            tokenStore.shells.updateBlocking(id) { it.withDetectedShells(shells, default) }
        },
        onRevoked = OnEnvironmentRevoked(tokenStore::revokeEnvironmentAndCollectTokenIds),
        owners = owners,
        commands = RedisEnvironmentCommandStore(redis, owners, namespace),
        replicaId = replicaId,
        config = config,
        clock = clock,
        openAcp = acp::openLocal,
        streams = CloudByteStreams(RedisBoundedByteStream(redis, bus, namespace, replicaId)),
        rateLimiter = auth.rateLimiter,
        newEnrollmentToken = { randomUrlSafeToken(24) },
        diagnostics = object : EnvironmentDiagnostics {
            override fun forLog(failure: Throwable) = failure.forDiagnosticLog()
            override fun describe(failure: Throwable) = failure.businessDiagnostic()
        },
    )

    internal val usageProbe: AcpUsageProbePort = object : AcpUsageProbePort {
        override suspend fun isActive(id: EnvironmentId): Boolean = activeGeneration(id) != null

        override suspend fun execute(
            id: EnvironmentId, command: EnvironmentOperation.RunOneShotCommand,
        ): AcpShellExecutionResult {
            val result = EnvironmentFileSystem(channel, id).runOneShot(command)
            return when (result) {
                is RemoteExecutionResult.Success -> {
                    val out = result.value
                    AcpShellExecutionResult.Completed(
                        AcpShellCommandResult(
                            exitCode = out.exitCode,
                            output = out.output,
                            timedOut = out.timedOut,
                            outputTruncated = out.outputTruncated,
                        ),
                    )
                }
                is RemoteExecutionResult.Failure -> when (result.state) {
                    is RemoteCallState.FailedDisconnectedUnknownOutcome,
                    is RemoteCallState.FailedNotDispatched,
                    -> AcpShellExecutionResult.EnvironmentOffline(result.agentFacingMessage)
                    else -> AcpShellExecutionResult.Failed(result.agentFacingMessage)
                }
            }
        }
    }

    @Volatile
    internal var terminalStore: TerminalStore? = null
        private set

    internal fun attachTerminalStore(store: RedisEnvironmentTerminalStore?) {
        terminalStore = store
        store?.onTerminalTerminated = { ref -> agentCliRegistry.revokeByTerminal(ref) }
    }

    public suspend fun activeGeneration(environmentId: EnvironmentId): ConnectionGeneration? = channel.activeGeneration(environmentId)

    public suspend fun closeAll() {
        withContext(NonCancellable) {
            try {
                channel.closeAll()
            } finally {
                job.cancelAndJoin()
            }
        }
    }
}

private class CloudEnvironmentInjector(
    private val agentCliRegistry: AgentCliCredentialRegistry,
    private val config: EnvironmentHubConfig,
    private val backendUrlProvider: () -> String,
    private val auth: EnvironmentAuthPort,
) : EnvironmentEnvInjector {
    override suspend fun inject(
        environmentId: EnvironmentId, operation: EnvironmentOperation.SpawnTerminal, agentId: AgentId, invocationId: String?,
    ): InjectedEnvironment {
        val issuedCli = agentCliRegistry.issue(
            hostKey = AgentCliHostKey(
                agentId = agentId,
                invocationId = invocationId.orEmpty(),
                environmentId = environmentId,
                connectionGeneration = null,
                terminalId = operation.terminalId,
            ),
            ttl = config.agentCliTokenTtlSeconds.seconds,
        )
        try {
            val variables = buildMap {
                val backendUrl = backendUrlProvider().trim()
                if (backendUrl.isNotEmpty()) put("KODEX_BACKEND_URL", backendUrl)
                put("KODEX_BACKEND_ID", auth.backendInstanceId.value)
                put("KODEX_AGENT_ID", agentId.value.toString())
                if (!invocationId.isNullOrBlank()) put("KODEX_INVOCATION_ID", invocationId)
                put("KODEX_BACKEND_TOKEN", issuedCli.plaintextToken)
            }
            return InjectedEnvironment(issuedCli.credentialId, variables)
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                kotlinx.coroutines.withTimeout(config.deadTimeoutMillis) { revokeCredential(issuedCli.credentialId) }
            }
            throw failure
        }
    }

    override suspend fun revokeCredential(credentialId: String) {
        agentCliRegistry.revokeByCredentialId(credentialId)
    }

    override suspend fun revokeByEnvironment(environmentId: EnvironmentId, generation: ConnectionGeneration?) {
        agentCliRegistry.revokeByEnvironment(environmentId, generation)
    }
}
