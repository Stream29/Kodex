@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpShellCommandResult
import io.github.stream29.kodex.acp.backend.AcpShellExecutionResult
import io.github.stream29.kodex.acp.backend.AcpUsageProbePort
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.backend.persistence.CloudByteStreams
import io.github.stream29.kodex.app.backend.persistence.CloudEnvironmentAuth
import io.github.stream29.kodex.app.backend.persistence.PostgresEnvironmentStore
import io.github.stream29.kodex.app.backend.persistence.RedisAcpBridges
import io.github.stream29.kodex.app.backend.persistence.RedisEnvironmentCommandStore
import io.github.stream29.kodex.app.backend.persistence.RedisEnvironmentOwnerDirectory
import io.github.stream29.kodex.app.backend.persistence.RedisEnvironmentTerminalStore
import io.github.stream29.kodex.app.backend.persistence.RedisStdioMcpStore
import io.github.stream29.kodex.app.backend.persistence.RedisTerminalOutputPullRelay
import io.github.stream29.kodex.app.backend.persistence.revokeByEnvironment
import io.github.stream29.kodex.backend.http.*
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.StdioMcpDispatchAdmission
import io.github.stream29.kodex.environment.host.EnvironmentAuthPort
import io.github.stream29.kodex.environment.host.EnvironmentChannel
import io.github.stream29.kodex.environment.host.EnvironmentDiagnostics
import io.github.stream29.kodex.environment.host.EnvironmentEnvInjector
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.EnvironmentHubConfig
import io.github.stream29.kodex.environment.host.ExternalPresealGate
import io.github.stream29.kodex.environment.host.InjectedEnvironment
import io.github.stream29.kodex.environment.host.NoOpPresealGate
import io.github.stream29.kodex.environment.host.OnEnvironmentRevoked
import io.github.stream29.kodex.environment.host.RemoteExecutionResult
import io.github.stream29.kodex.environment.host.TerminalOutputPullResult
import io.github.stream29.kodex.environment.host.TerminalOutputPullWireResult
import io.github.stream29.kodex.environment.host.pullTerminalOutput
import io.github.stream29.kodex.env.protocol.DecodedTerminalOutputChunk
import io.github.stream29.kodex.env.protocol.decodeTerminalOutputChunk
import io.github.stream29.kodex.mcp.cloud.EnvironmentStdioMcpControl
import io.github.stream29.kodex.mcp.cloud.StdioMcpDirectory
import io.github.stream29.kodex.shell.ShellCatalogService
import io.github.stream29.kodex.shell.ShellProbePort
import io.github.stream29.kodex.terminal.TerminalOutputPullOutcome
import io.github.stream29.kodex.terminal.TerminalOutputPullPort
import io.github.stream29.kodex.terminal.TerminalStore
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
public class EnvironmentConnectionHub internal constructor(
    auth: CloudEnvironmentAuth,
    injector: EnvironmentEnvInjector,
    onRevoked: OnEnvironmentRevoked,
    environments: PostgresEnvironmentStore,
    internal val shellCatalog: ShellCatalogService,
    internal val config: EnvironmentHubConfig = EnvironmentHubConfig(),
    internal val backendUrlProvider: () -> String = { "" },
    internal val clock: Clock = Clock.System,
    public val agentCliRegistry: AgentCliCredentialRegistry,
    internal val redis: SharedRedisClient,
    internal val bus: RedisPubSubBus,
    internal val namespace: String,
    internal val replicaId: String,
    internal val enableTerminalOutputPull: Boolean = true,
    presealGate: ExternalPresealGate = NoOpPresealGate,
    onEnvironmentStateChanged: () -> Unit = {},
    onEnvironmentUnsettled: (String) -> Unit = {},
) {
    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.Default + job)
    internal val owners = RedisEnvironmentOwnerDirectory(bus, redis, namespace, config.deadTimeoutMillis)
    internal val acp: RedisAcpBridges = RedisAcpBridges(
        ::currentChannel, owners, agentCliRegistry, scope, redis, bus, namespace, replicaId,
        backendUrlProvider = backendUrlProvider,
    )
    private val stateLock = Any()
    internal val stdioMcp: EnvironmentStdioMcpControl = EnvironmentStdioMcpControl(
        stateLock = stateLock,
        transport = ::dispatchStdio,
        directory = StdioMcpDirectory(RedisStdioMcpStore(redis, bus, owners, namespace, replicaId, Throwable::forDiagnosticLog)),
    )

    private fun currentChannel(): EnvironmentChannel = channel

    private suspend fun dispatchStdio(
        id: EnvironmentId, operation: EnvironmentOperation, admission: StdioMcpDispatchAdmission,
    ): RemoteCallState = channel.dispatchCall(id, operation, stdioAdmission = admission)
    public val channel: EnvironmentChannel = EnvironmentChannel(
        stateLock = stateLock,
        onStdioConnected = stdioMcp::connectedLocked,
        onStdioDisconnected = stdioMcp::disconnectedLocked,
        onStdioState = stdioMcp::accept,
        admitStdio = stdioMcp::admitsLocked,
        store = environments,
        auth = auth,
        injector = injector,
        onRevoked = onRevoked,
        owners = owners,
        commands = RedisEnvironmentCommandStore(redis, bus, owners, scope, namespace, replicaId),
        replicaId = replicaId,
        config = config,
        clock = clock,
        admitAcpPreparation = acp::admitLocalPreparation,
        onAcpMonitorTick = acp::onMonitorTick,
        streams = CloudByteStreams(RedisBoundedByteStream(redis, bus, namespace, replicaId)),
        rateLimiter = auth.rateLimiter,
        newEnrollmentToken = { randomUrlSafeToken(24) },
        diagnostics = object : EnvironmentDiagnostics {
            override fun forLog(failure: Throwable) = failure.forDiagnosticLog()
            override fun describe(failure: Throwable) = failure.businessDiagnostic()
        },
        presealGate = presealGate,
        onEnvironmentStateChanged = onEnvironmentStateChanged,
        onEnvironmentUnsettled = onEnvironmentUnsettled,
    )

    private val pullRelay: RedisTerminalOutputPullRelay? = if (enableTerminalOutputPull) {
        RedisTerminalOutputPullRelay(::currentChannel, redis, scope, namespace, replicaId).also {
            channel.terminalPullRelay = it
            it.start()
        }
    } else {
        null
    }

    internal val terminalOutputPullPort: TerminalOutputPullPort? = if (enableTerminalOutputPull) {
        TerminalOutputPullPort { environmentId, ref, dispatchTicket, offset, limit, observedTotal, deadline ->
            // Null is a non-retryable host abort (missing owner/relay, lost owner, or expired budget);
            // wire Unavailable marks a retryable host failure (transport error or generation switch with live owner).
            val pulled = channel.pullTerminalOutput(environmentId, ref, dispatchTicket, offset, limit, observedTotal, deadline)
                ?: return@TerminalOutputPullPort TerminalOutputPullOutcome.Unavailable
            val generation: ConnectionGeneration
            val decoded = when (pulled) {
                TerminalOutputPullWireResult.Busy -> return@TerminalOutputPullPort TerminalOutputPullOutcome.Busy
                TerminalOutputPullWireResult.InvalidCursor -> return@TerminalOutputPullPort TerminalOutputPullOutcome.InvalidCursor
                TerminalOutputPullWireResult.Unavailable -> return@TerminalOutputPullPort TerminalOutputPullOutcome.RetryableUnavailable
                is TerminalOutputPullResult.Decoded -> {
                    generation = pulled.generation
                    pulled.value
                }
                is TerminalOutputPullResult.Succeeded -> {
                    generation = pulled.generation
                    decodeTerminalOutputChunk(pulled.chunk)
                }
            }
            when (decoded) {
                is DecodedTerminalOutputChunk.Chunk -> TerminalOutputPullOutcome.Chunk(
                    slice = decoded.slice,
                    sealed = decoded.sealed,
                    sealIncomplete = decoded.sealIncomplete,
                    generation = generation,
                )
                DecodedTerminalOutputChunk.NotRetained -> TerminalOutputPullOutcome.NotRetained
                is DecodedTerminalOutputChunk.OffsetOutOfRange -> TerminalOutputPullOutcome.OffsetOutOfRange(decoded.totalByteCount)
                is DecodedTerminalOutputChunk.Invalid -> TerminalOutputPullOutcome.Unavailable
            }
        }
    } else {
        null
    }

    internal val usageProbe: AcpUsageProbePort = object : AcpUsageProbePort {
        override suspend fun isActive(id: EnvironmentId): Boolean = channel.activeGeneration(id) != null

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

    /** Credential verification runs before a request principal has been established. */
    internal suspend fun activeGeneration(environmentId: EnvironmentId): ConnectionGeneration? = owners.current(environmentId)?.generation

    public suspend fun closeAll() {
        withContext(NonCancellable) {
            try {
                channel.terminalPullRelay = null
                pullRelay?.close()
                channel.closeAll()
            } finally {
                job.cancelAndJoin()
            }
        }
    }
}

internal class CloudEnvironmentInjector(
    private val agentCliRegistry: AgentCliCredentialRegistry,
    private val config: EnvironmentHubConfig,
    private val backendUrlProvider: () -> String,
    private val auth: EnvironmentAuthPort,
) : EnvironmentEnvInjector {
    override suspend fun inject(
        environmentId: EnvironmentId, operation: EnvironmentOperation.SpawnTerminal, agentId: AgentId, invocationId: String?,
    ): InjectedEnvironment {
        val backendUrl = backendUrlProvider().trim()
        val backendId = auth.backendInstanceId.value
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
        val variables = buildMap {
            if (backendUrl.isNotEmpty()) put("KODEX_BACKEND_URL", backendUrl)
            put("KODEX_BACKEND_ID", backendId)
            put("KODEX_AGENT_ID", agentId.value.toString())
            if (!invocationId.isNullOrBlank()) put("KODEX_INVOCATION_ID", invocationId)
            put("KODEX_BACKEND_TOKEN", issuedCli.plaintextToken)
        }
        return InjectedEnvironment(issuedCli.credentialId, variables)
    }

    override suspend fun revokeCredential(credentialId: String) {
        agentCliRegistry.revokeByCredentialId(credentialId)
    }

    override suspend fun revokeByEnvironment(environmentId: EnvironmentId, generation: ConnectionGeneration?) {
        agentCliRegistry.revokeByEnvironment(environmentId, generation)
    }
}

internal fun shellProbe(currentHub: () -> EnvironmentConnectionHub?): ShellProbePort =
    ShellProbePort { environmentId ->
        val hub = currentHub()
            ?: rejectBusiness(
                BusinessErrorCode.UNAVAILABLE,
                "Environment hub is unavailable; cannot refresh shells for '${environmentId.value}'.",
            )
        when (val outcome = hub.channel.dispatchCall(environmentId, EnvironmentOperation.ProbeShells)) {
            is RemoteCallState.Succeeded -> {
                val probed = outcome.result as? EnvironmentOperationResult.ShellsProbed
                    ?: throw BusinessRejected(
                        BusinessErrorCode.INTERNAL,
                        BusinessEffect.NotApplied,
                        message = "Unexpected ProbeShells result type: ${outcome.result::class.simpleName}.",
                    )
                probed
            }
            is RemoteCallState.FailedToolError -> throw BusinessRejected(
                BusinessErrorCode.UNAVAILABLE,
                BusinessEffect.NotApplied,
                message = "Failed to probe shells on environment '${environmentId.value}': ${outcome.message}",
            )
            is RemoteCallState.FailedNotDispatched -> throw BusinessRejected(
                BusinessErrorCode.UNAVAILABLE,
                BusinessEffect.NotApplied,
                message = "Environment '${environmentId.value}' is unavailable for shell refresh (${outcome.reason}): ${outcome.message}",
            )
            is RemoteCallState.FailedDisconnectedUnknownOutcome -> throw BusinessRejected(
                BusinessErrorCode.UNAVAILABLE,
                BusinessEffect.Unknown,
                message = "Environment '${environmentId.value}' disconnected during shell refresh: ${outcome.message}",
            )
            is RemoteCallState.CancelledByBackend -> throw BusinessRejected(
                BusinessErrorCode.UNAVAILABLE,
                BusinessEffect.NotApplied,
                message = "Shell refresh for environment '${environmentId.value}' was cancelled: ${outcome.reason ?: "cancelled"}",
            )
        }
    }

public typealias AgentCliHostKey = io.github.stream29.kodex.rpc.models.AgentCliHostKey
public typealias AgentCliCredentialRegistry = io.github.stream29.kodex.auth.AgentCliCredentialRegistry
