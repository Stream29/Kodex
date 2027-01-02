@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpBridgeQueries
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.HubAcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.HubAcpEnvironmentUsagePort
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentruntime.composition.buildMasterAgentRuntime
import io.github.stream29.kodex.agentruntime.composition.ownerBoundAgentRuntimeFactory
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.RetainedCancellingHandoffResult
import io.github.stream29.kodex.agentruntime.contract.RetainedCancellingTurnTakeover
import io.github.stream29.kodex.agentruntime.contract.TurnStreamSink
import io.github.stream29.kodex.agentsession.*
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.PreparedSessionTitleTarget
import io.github.stream29.kodex.agentsession.contract.SessionTitleGenerationResult
import io.github.stream29.kodex.agentsession.contract.SessionTitleGenerator
import io.github.stream29.kodex.agentsession.contract.getAgentAncestry
import io.github.stream29.kodex.agentsession.contract.sanitizeGeneratedSessionTitle
import io.github.stream29.kodex.agentsession.contract.truncateSessionTitleInput
import io.github.stream29.kodex.agentsession.notification.TurnNotificationSource
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentsession.postgres.ResourceProjectionReader
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.AgentTurnSettlement
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresErrorKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.activeAgentOwner
import io.github.stream29.kodex.agentstorage.postgres.reviewAgentTarget
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryStatus
import io.github.stream29.kodex.agentturn.contract.TurnStopReason
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.agentturn.core.TurnWakeupSource
import io.github.stream29.kodex.agentturn.core.TurnWakeupWorker
import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.agentturn.redis.ManagedRetentionCandidatePage
import io.github.stream29.kodex.agentturn.redis.ManagedRetentionControlsSlice
import io.github.stream29.kodex.agentturn.redis.ManagedRetentionRedisSnapshot
import io.github.stream29.kodex.agentturn.redis.ManagedRetentionRetireResult
import io.github.stream29.kodex.agentturn.redis.ManagedRetentionWakeResult
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.app.backend.persistence.CloudAcpLostOwnerFailurePort
import io.github.stream29.kodex.app.backend.persistence.CloudAgentCliHostLiveness
import io.github.stream29.kodex.app.backend.persistence.CloudCommandAdmission
import io.github.stream29.kodex.app.backend.persistence.CloudCommitHints
import io.github.stream29.kodex.app.backend.persistence.CloudEnvironmentAuth
import io.github.stream29.kodex.app.backend.persistence.CloudFreshTurnRuntimeOpener
import io.github.stream29.kodex.app.backend.persistence.CloudMembershipRuntime
import io.github.stream29.kodex.app.backend.persistence.CloudRunGenerationContinuityCheck
import io.github.stream29.kodex.app.backend.persistence.CloudStorage
import io.github.stream29.kodex.app.backend.persistence.CloudWatchdogReconciliationDependencies
import io.github.stream29.kodex.app.backend.persistence.PostgresAcpClientConfigStore
import io.github.stream29.kodex.app.backend.persistence.PostgresAdminStore
import io.github.stream29.kodex.app.backend.persistence.PostgresAuthTokenStore
import io.github.stream29.kodex.app.backend.persistence.PostgresDeviceAuthStore
import io.github.stream29.kodex.app.backend.persistence.PostgresEmailAccountStore
import io.github.stream29.kodex.app.backend.persistence.PostgresEnvironmentShellStore
import io.github.stream29.kodex.app.backend.persistence.PostgresEnvironmentStore
import io.github.stream29.kodex.app.backend.persistence.PostgresEventWaits
import io.github.stream29.kodex.app.backend.persistence.PostgresMcpAuthorizingObserver
import io.github.stream29.kodex.app.backend.persistence.PostgresMcpServerStore
import io.github.stream29.kodex.app.backend.persistence.PostgresOAuthAttemptStore
import io.github.stream29.kodex.app.backend.persistence.PostgresPasskeyStore
import io.github.stream29.kodex.app.backend.persistence.PostgresProviderStore
import io.github.stream29.kodex.app.backend.persistence.PostgresTerminalEvents
import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSettingsStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUserNotificationHookStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUserTenantStore
import io.github.stream29.kodex.app.backend.persistence.PostgresWebPushSubscriptionStore
import io.github.stream29.kodex.app.backend.persistence.RedisAgentCliCredentialStore
import io.github.stream29.kodex.app.backend.persistence.RedisEnvironmentTerminalStore
import io.github.stream29.kodex.app.backend.persistence.RedisIpAttemptLimiter
import io.github.stream29.kodex.app.backend.persistence.authRevocationPublisher
import io.github.stream29.kodex.app.backend.persistence.bindCloudCommitHints
import io.github.stream29.kodex.app.backend.persistence.bindCloudProjectionWriteSinks
import io.github.stream29.kodex.app.backend.persistence.broadcastTenantDeletionInvalidation
import io.github.stream29.kodex.app.backend.persistence.cloudTenantInvitations
import io.github.stream29.kodex.app.backend.persistence.formatBoundBackendBaseUrl
import io.github.stream29.kodex.app.backend.persistence.handleCloudTurnWakeup
import io.github.stream29.kodex.app.backend.persistence.monitorCloudCredentialRevocations
import io.github.stream29.kodex.app.backend.persistence.openCloudStorage
import io.github.stream29.kodex.app.backend.persistence.publishClusterInstanceHeartbeat
import io.github.stream29.kodex.app.backend.persistence.reconcileClaimedWatchdogEntry
import io.github.stream29.kodex.app.backend.persistence.resolveCloudWatchdogOwner
import io.github.stream29.kodex.app.backend.persistence.resolveMcpOAuthRedirectUri
import io.github.stream29.kodex.app.backend.persistence.terminalAuthFloor
import io.github.stream29.kodex.app.backend.persistence.validateRedisKeyRootsContract
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.auth.AgentPrincipal
import io.github.stream29.kodex.auth.AuthService
import io.github.stream29.kodex.auth.AuthenticatedAgentCaller
import io.github.stream29.kodex.auth.EmailVerificationMode
import io.github.stream29.kodex.auth.EmailVerificationPolicy
import io.github.stream29.kodex.auth.EmailVerificationService
import io.github.stream29.kodex.auth.TenantMembershipService
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentMaxFrameBytes
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.OnEnvironmentRevoked
import io.github.stream29.kodex.environment.host.runAgentWebSocketSession
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.eventing.router.TurnFact
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.mcp.backend.McpBackendManager
import io.github.stream29.kodex.mcp.backend.McpLogin
import io.github.stream29.kodex.mcp.backend.createMcpManager
import io.github.stream29.kodex.mcp.backend.createMcpOAuthClient
import io.github.stream29.kodex.mcp.cloud.RemoteMcpService
import io.github.stream29.kodex.mcp.cloud.remoteMcpService
import io.github.stream29.kodex.openai.client.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as ModelClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as LoginClient
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogSnapshot
import io.github.stream29.kodex.provider.OpenAiSessionTitleGenerator
import io.github.stream29.kodex.provider.OpenAiTitleResult
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.provider.ProviderOAuth
import io.github.stream29.kodex.provider.SessionTitleExecutionTarget
import io.github.stream29.kodex.provider.SessionTitleTarget
import io.github.stream29.kodex.provider.TitleStructuredOutput
import io.github.stream29.kodex.provider.llm.acp.probeAcpConfigOptions
import io.github.stream29.kodex.provider.llm.createLlmProvider
import io.github.stream29.kodex.provider.llm.createStructuredOutput
import io.github.stream29.kodex.provider.llm.listModels
import io.github.stream29.kodex.terminal.ScriptRunService
import io.github.stream29.kodex.terminal.TerminalShellPort
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Startup handoff exposed by [CloudBackendAssembly] so root assembly can bind the §3.5 recovery
 * coordinator to the process's single [CloudTurnRecoveryGate] before worker/watchdog consumption
 * opens and without blocking recovery itself on the closed gate.
 *
 * [turnStore] and [persistence] are raw un-gated handles, and [ensureLifecycleAdmission] checks
 * process drain/shutdown only so recovery cannot self-deadlock while [gate] is closed.
 */
internal class CloudTurnRecoveryStartupContext(
    val role: CloudBackendRole,
    val gate: CloudTurnRecoveryGate,
    val scope: CoroutineScope,
    val database: PostgresDatabase,
    val turnStore: RedisTurnStoreHandle,
    val persistence: CloudStorage,
    val activeHub: EnvironmentConnectionHub,
    val onTurnSettled: suspend (AgentId, AgentTurnSettlement) -> Unit,
    val isDraining: () -> Boolean,
    val ensureLifecycleAdmission: () -> Unit,
    val liveChangeReader: LiveChangeReader? = null,
    val detailInvalidations: AgentDetailInvalidationDispatcher? = null,
    val agentStateHintBridge: AgentStateProcessHintBridge? = null,
    val onCoordinatorEvent: ((CloudTurnRecoveryCoordinatorEvent) -> Unit)? =
        composeCoordinatorEventFanout(liveChangeReader, detailInvalidations, agentStateHintBridge),
)

/**
 * Indivisible process-shared API U11 projection runtime group bound to [CloudBackendAssembly]'s
 * single [CloudTurnRecoveryGate] and API lifecycle (§2.6, §3.3, §3.5, §4.2, U11).
 *
 * Published atomically by object identity only after [detailInvalidations] is installed,
 * [liveChangeReader] is started, the singleton [CloudTurnRecoveryCoordinator] is bound with
 * same-source event fan-out to both [liveChangeReader] and [detailInvalidations], and both
 * [personalPump] (`H_agent`) and the orthogonal [resourceScheduler] (`h_resource`) are
 * constructed. Neither consumer performs background work while zero subscriptions are registered.
 */
internal class CloudApiProjectionRuntime(
    val liveChangeReader: LiveChangeReader,
    val personalPump: PersonalProjectionPump,
    val resourceScheduler: TenantResourceScheduler,
    val detailInvalidations: AgentDetailInvalidationDispatcher,
)

private fun composeCoordinatorEventFanout(
    liveChangeReader: LiveChangeReader?,
    detailInvalidations: AgentDetailInvalidationDispatcher?,
    agentStateHintBridge: AgentStateProcessHintBridge? = null,
): ((CloudTurnRecoveryCoordinatorEvent) -> Unit)? {
    val upstream: ((CloudTurnRecoveryCoordinatorEvent) -> Unit)? = when {
        liveChangeReader != null && detailInvalidations != null -> { event ->
            var firstFailure: Throwable? = null
            try {
                liveChangeReader.onCoordinatorEvent(event)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                firstFailure = failure
            }
            try {
                detailInvalidations.onCoordinatorEvent(event)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                val existing = firstFailure
                if (existing == null) {
                    firstFailure = failure
                } else if (existing !== failure) {
                    existing.addSuppressed(failure)
                }
            }
            firstFailure?.let { throw it }
        }
        liveChangeReader != null -> liveChangeReader::onCoordinatorEvent
        detailInvalidations != null -> detailInvalidations::onCoordinatorEvent
        else -> null
    }
    return if (agentStateHintBridge != null) {
        agentStateHintBridge.composeCoordinatorEventListener(
            upstream = upstream,
            notifyOnUnmappedAgentHints = true,
        )
    } else {
        upstream
    }
}

/** One assembly per server lifetime. Retain acquired resources even if a later constructor fails. */
internal class CloudBackendAssembly(
    scope: CoroutineScope,
    private val protocolVersion: String,
    private val config: CloudBackendServerConfig,
    private val database: PostgresDatabase,
    private val createClient: () -> ModelClient,
    private val checkAdmission: () -> Unit,
    private val checkRedisReady: suspend () -> Boolean,
    private val environmentBridge: CloudEnvironmentRuntimeBridge,
    private val turnStore: RedisTurnStoreHandle,
    private val turnWakeupSource: TurnWakeupSource?,
    private val sharedRedis: SharedRedisClient,
    private val turnStreaming: TurnStreamSink?,
    private val streamingReader: StreamingContentReader?,
    private val onQuestionAskedFact: ((TurnFact.AskCreated) -> Unit)? = null,
    private val webPushConfig: CloudWebPushConfig? = null,
    /** Single process-local §3.5 recovery readiness barrier shared by Worker, Watchdog, and API control. */
    val recoveryGate: CloudTurnRecoveryGate = CloudTurnRecoveryGate(turnStore),
    /**
     * Optional custom startup binder replacing the default [bindCloudTurnRecoveryCoordinator]
     * handoff after persistence/hub open and before worker/watchdog loops start. When `null`,
     * [CloudBackendAssembly] binds the production recovery coordinator directly once per process.
     */
    private val onBindTurnRecovery: (suspend (CloudTurnRecoveryStartupContext) -> Unit)? = null,
    /**
     * Optional RL33 D-layer / §7 recovery overrides (3-state `turn_status` scanner/reader/sealer
     * and [CloudAcpLostOwnerFailurePort]); defaults stay strictly fail-closed where DDL is unbound.
     */
    private val turnRecoveryPorts: CloudWorkerTurnRecoveryPorts = CloudWorkerTurnRecoveryPorts(),
) : CoroutineCloseable {
    /** Compatibility for withCloudBackendServer; its flags cannot select a different production role. */
    constructor(
        scope: CoroutineScope, protocolVersion: String, config: CloudBackendServerConfig, database: PostgresDatabase,
        createClient: () -> ModelClient, checkAdmission: () -> Unit, checkRedisReady: suspend () -> Boolean,
        environmentBridge: CloudEnvironmentRuntimeBridge, turnStore: RedisTurnStoreHandle, turnWakeupSource: TurnWakeupSource,
        enableTurnWakeupWorker: Boolean, enableTurnWatchdog: Boolean, sharedRedis: SharedRedisClient,
        turnStreaming: TurnStreamSink, streamingReader: StreamingContentReader,
    ) : this(
        scope, protocolVersion, config.also {
            require(enableTurnWakeupWorker == it.role.runsWorker && enableTurnWatchdog == it.role.runsWorker)
        }, database, createClient, checkAdmission, checkRedisReady, environmentBridge, turnStore, turnWakeupSource,
        sharedRedis, turnStreaming, streamingReader,
    )

    private val role = config.role
    private val owner = scope.supervisorChildScope()
    private val fatal = AtomicReference<Throwable?>(null)
    private val criticalFailure = CoroutineExceptionHandler { context, failure ->
        if (failure is StorageHandoff) {
            if (role.runsWorker) closeWorkerAdmission()
            return@CoroutineExceptionHandler
        }
        fatal.compareAndSet(null, failure)
        serverLogger.error(failure.forDiagnosticLog()) { "${context[CoroutineName]?.name ?: "Cloud background task"} stopped unexpectedly." }
    }
    private val backgroundScope = owner.supervisorChildScope(criticalFailure)
    private val persistenceScope = CoroutineScope(owner.coroutineContext + SupervisorJob() + criticalFailure)
    private val consumers = if (role.runsWorker) backgroundScope.supervisorChildScope() else null
    private val executions = if (role.runsWorker) SupervisorJob() else null
    private val drainLock = Any()
    @Volatile private var draining = false
    @Volatile private var workerAdmissionClosed = false
    private val workerDrainSignal = MutableStateFlow(false)
    private var detachStorageHandoff: AutoCloseable? = null
    private var closeHub: suspend () -> Unit = {}
    private var closeApi: suspend () -> Unit = {}
    private var drainApi: suspend () -> Unit = {}
    private var probe: CloudWorkerProbeServer? = null
    private var bridges: AcpBridgeRegistry? = null
    private val notificationSource = TurnNotificationSource()
    private var notifications: CloudNotificationHookDispatcher? = null
    private var webPush: CloudWebPushService? = null
    private var frontendHooks: CloudFrontendErrorHookDispatcher? = null
    private var terminalStore: RedisEnvironmentTerminalStore? = null
    private var loginClient: LoginClient? = null
    private var client: ModelClient? = null
    private var providerManager: ProviderManager? = null
    private var remoteService: RemoteMcpService? = null
    private var manager: McpBackendManager? = null
    private val projectionWriteSink = AtomicReference<AutoCloseable?>(null)
    private var commitHints: CloudCommitHints? = null
    private var storage: CloudStorage? = null
    private var cliAssetService: CloudCliAssetService? = null
    private var smtpDelivery: SmtpDelivery? = null
    private val subscriptionsRef = AtomicReference<CloudBusinessSubscriptions?>(null)
    private val recoveryCoordinator = AtomicReference<CloudTurnRecoveryCoordinator?>(null)
    private val turnRecoveryBound = AtomicBoolean(false)
    private val apiProjectionRuntimeRef = AtomicReference<CloudApiProjectionRuntime?>(null)
    private val apiProjectionRuntimeBound = AtomicBoolean(false)
    @Volatile private var hubDrainCheck: () -> Boolean = { false }
    private val workspaceObservationHost = WorkspaceObservationHostSlot(
        runsApi = role.runsApi,
        parentScope = backgroundScope,
        isDraining = { draining || hubDrainCheck() },
        requireApiProjectionRuntime = ::requireApiProjectionRuntime,
    )
    private val installedWorkspaceObservationRef = AtomicReference<InstalledWorkspaceObservation?>(null)
    private val installedAgentStateObservationRef = AtomicReference<InstalledAgentStateObservation?>(null)
    private val agentDetailAcpOptionsRevisionSourceRef = AtomicReference<AgentDetailAcpOptionsRevisionSource?>(null)
    private val agentDetailObservationServiceRef = AtomicReference<AgentDetailObservationService?>(null)
    private val agentDetailRevocationWakeHub = CloudAgentDetailRevocationWakeHub()

    /**
     * Indivisible process-shared API U11 projection runtime group (`LiveChangeReader`,
     * `PersonalProjectionPump`, independent `TenantResourceScheduler`), or `null` when
     * `!role.runsApi`, before activation completes, while draining, or after close.
     */
    val apiProjectionRuntime: CloudApiProjectionRuntime?
        get() = if (draining) null else apiProjectionRuntimeRef.get()

    /**
     * Returns the active process-shared API U11 projection runtime group as one atomic bundle.
     *
     * @throws BackendStopping if this assembly is draining.
     * @throws IllegalStateException if `!role.runsApi`, activation has not completed, or it is closed.
     */
    fun requireApiProjectionRuntime(): CloudApiProjectionRuntime {
        if (draining) throw BackendStopping()
        check(role.runsApi) {
            "API projection runtime is only available on API-enabled processes."
        }
        return checkNotNull(apiProjectionRuntimeRef.get()) {
            "API projection runtime is not active for this CloudBackendAssembly."
        }
    }

    /**
     * Single process-shared API [LiveChangeReader] bound to [recoveryGate] for this assembly's
     * lifetime, or `null` when `!role.runsApi`, before live observation activation, while draining,
     * or after close.
     */
    val liveChangeReader: LiveChangeReader?
        get() = apiProjectionRuntime?.liveChangeReader

    /**
     * Returns the active process-shared API [LiveChangeReader] bound to [recoveryGate].
     *
     * @throws BackendStopping if this assembly is draining.
     * @throws IllegalStateException if `!role.runsApi`, activation has not completed, or the reader is closed.
     */
    fun requireLiveChangeReader(): LiveChangeReader =
        requireApiProjectionRuntime().liveChangeReader

    /**
     * Single process-shared API [AgentDetailInvalidationDispatcher] reusing the same
     * [CloudTurnRecoveryCoordinator] shared channel as [liveChangeReader], or `null` when
     * `!role.runsApi`, before activation completes, while draining, or after close (§4.4).
     */
    val detailInvalidations: AgentDetailInvalidationDispatcher?
        get() = apiProjectionRuntime?.detailInvalidations

    /**
     * Returns the active process-shared API [AgentDetailInvalidationDispatcher] bound to this
     * assembly's single shared invalidation channel (§4.4).
     *
     * @throws BackendStopping if this assembly is draining.
     * @throws IllegalStateException if `!role.runsApi`, activation has not completed, or it is closed.
     */
    fun requireDetailInvalidations(): AgentDetailInvalidationDispatcher =
        requireApiProjectionRuntime().detailInvalidations

    /**
     * Non-generic lifecycle and verified-principal revocation handle for the single installed API
     * U12 [WorkspaceObservationRuntime], or `null` when `!role.runsApi`, not yet installed, while
     * draining, or after close.
     */
    val workspaceObservationLifecycle: WorkspaceObservationLifecycleHandle?
        get() = if (draining || hubDrainCheck()) null else installedWorkspaceObservationRef.get()?.takeIf { !it.isClosed }
            ?: workspaceObservationHost.activeLifecycleHandle

    /**
     * Single installed API-process G168 [InstalledWorkspaceObservation] bundle (U12 runtime, U13
     * `PersonalAggregateReader`, `WorkspaceObservationAuthorization`, `WorkspaceResourceCoverageRebuilder`,
     * `WorkspaceObservationRevocationBridge`, and `WorkspaceObservationGateway`), or `null` when
     * `!role.runsApi`, before activation completes, while draining, or after close (§4.1–§4.5).
     */
    val installedWorkspaceObservation: InstalledWorkspaceObservation?
        get() = if (draining || hubDrainCheck()) null else installedWorkspaceObservationRef.get()?.takeIf { !it.isClosed }

    /**
     * Ready-to-bind single-process G168 [WorkspaceObservationGateway] for HTTP/SSE routes, or
     * `null` when `!role.runsApi`, before activation completes, while draining, or after close (§4.1–§4.5).
     */
    val workspaceObservationGateway: WorkspaceObservationGateway?
        get() = installedWorkspaceObservation?.gateway

    /**
     * Returns the active single-process G168 [WorkspaceObservationGateway] ready for route binding (§4.1–§4.5).
     *
     * @throws BackendStopping if this assembly is draining or closed.
     * @throws IllegalStateException if `!role.runsApi` or activation has not completed.
     */
    fun requireWorkspaceObservationGateway(): WorkspaceObservationGateway {
        if (draining || hubDrainCheck()) throw BackendStopping()
        check(role.runsApi) {
            "WorkspaceObservationGateway is only available on API-enabled processes."
        }
        val installed = checkNotNull(installedWorkspaceObservationRef.get()) {
            "WorkspaceObservationGateway is not active for this CloudBackendAssembly."
        }
        if (installed.isClosed) throw BackendStopping()
        return installed.gateway
    }

    /**
     * Single installed API-process A72 [InstalledAgentStateObservation] bundle (`AgentStateProcessHintBridge`,
     * `AgentStateObservationReader`, `AgentStateObservationStream`), or `null` when `!role.runsApi`,
     * before activation completes, while draining, or after close (§4.5).
     */
    val installedAgentStateObservation: InstalledAgentStateObservation?
        get() = if (draining || hubDrainCheck()) null else installedAgentStateObservationRef.get()?.takeIf { !it.isClosed }

    /**
     * Ready-to-bind single-process A72 [AgentStateObservationStream] for target-scoped `AgentState`
     * observation routes, or `null` when `!role.runsApi`, before activation completes, while
     * draining, or after close (§4.5).
     */
    val agentStateObservationStream: AgentStateObservationStream?
        get() = installedAgentStateObservation?.stream

    /**
     * Returns the active single-process A72 [AgentStateObservationStream] ready for route binding (§4.5).
     *
     * @throws BackendStopping if this assembly is draining or closed.
     * @throws IllegalStateException if `!role.runsApi` or activation has not completed.
     */
    fun requireAgentStateObservationStream(): AgentStateObservationStream {
        if (draining || hubDrainCheck()) throw BackendStopping()
        check(role.runsApi) {
            "AgentStateObservationStream is only available on API-enabled processes."
        }
        val installed = checkNotNull(installedAgentStateObservationRef.get()) {
            "AgentStateObservationStream is not active for this CloudBackendAssembly."
        }
        if (installed.isClosed) throw BackendStopping()
        return installed.stream
    }

    /**
     * Ready-to-bind single-process personal [AgentDetailAcpOptionsRevisionSource] backed by
     * [AgentControlOperations.observePersonalAcpOptionsRevision], or `null` when `!role.runsApi`,
     * before API assembly binds [AgentControlOperations], while draining, or after close (§4.4).
     */
    val agentDetailAcpOptionsRevisionSource: AgentDetailAcpOptionsRevisionSource?
        get() = if (draining || hubDrainCheck()) null else agentDetailAcpOptionsRevisionSourceRef.get()

    /**
     * Returns the active single-process personal [AgentDetailAcpOptionsRevisionSource] ready for
     * A52 detail synthesis binding (§4.4).
     *
     * @throws BackendStopping if this assembly is draining or closed.
     * @throws IllegalStateException if `!role.runsApi` or API assembly has not bound it yet.
     */
    fun requireAgentDetailAcpOptionsRevisionSource(): AgentDetailAcpOptionsRevisionSource {
        if (draining || hubDrainCheck()) throw BackendStopping()
        check(role.runsApi) {
            "AgentDetailAcpOptionsRevisionSource is only available on API-enabled processes."
        }
        return checkNotNull(agentDetailAcpOptionsRevisionSourceRef.get()) {
            "AgentDetailAcpOptionsRevisionSource is not active for this CloudBackendAssembly."
        }
    }

    /**
     * Ready-to-bind single-process personal A52 [AgentDetailObservationService], or `null` when
     * `!role.runsApi`, before activation completes, while draining, or after close (§4.4).
     */
    val agentDetailObservationService: AgentDetailObservationService?
        get() = if (draining || hubDrainCheck()) null else agentDetailObservationServiceRef.get()

    /**
     * Returns the active single-process personal A52 [AgentDetailObservationService] ready for
     * route binding (§4.4).
     *
     * @throws BackendStopping if this assembly is draining or closed.
     * @throws IllegalStateException if `!role.runsApi` or activation has not completed.
     */
    fun requireAgentDetailObservationService(): AgentDetailObservationService {
        if (draining || hubDrainCheck()) throw BackendStopping()
        check(role.runsApi) {
            "AgentDetailObservationService is only available on API-enabled processes."
        }
        return checkNotNull(agentDetailObservationServiceRef.get()) {
            "AgentDetailObservationService is not active for this CloudBackendAssembly."
        }
    }

    /**
     * Installs the single API-process U12 [WorkspaceObservationRuntime] once after U11
     * [apiProjectionRuntime] activation succeeds, returning a strongly-typed
     * [WorkspaceObservationHostBinding] with zero unchecked generic casts (§4.1–4.3, U12).
     *
     * Requires caller-supplied real U13/U14 [dependencies]; provides no default/fake stubs and
     * does not expose or enable HTTP/SSE routes prematurely.
     */
    suspend fun <A, E, F> installWorkspaceObservation(
        dependencies: WorkspaceObservationHostDependencies<A, E, F>,
    ): WorkspaceObservationHostBinding<A, E, F> =
        workspaceObservationHost.install(dependencies)

    /**
     * Revokes and awaits teardown of the shared U12 observer for a verified deleted/revoked
     * [owner]. No-op returning `false` on Worker-only processes or before installation.
     */
    suspend fun revokeWorkspaceOwner(owner: ProjectionOwner): Boolean {
        installedAgentStateObservationRef.get()?.notifyOwnerAccessChanged(owner)
        agentDetailRevocationWakeHub.notifyOwner(owner)
        val installed = installedWorkspaceObservationRef.get()
        return if (installed != null) {
            installed.revokeOwner(owner)
        } else {
            workspaceObservationHost.revokeOwner(owner)
        }
    }

    /**
     * Revokes and awaits teardown of the shared U12 observer for a verified deleted/revoked user
     * `(tenantId, userId)`. Do not infer principal deletion from single-device/session/token revocation.
     */
    suspend fun revokeWorkspaceUser(tenantId: TenantId, userId: UserId): Boolean {
        installedAgentStateObservationRef.get()?.notifyUserAccessChanged(tenantId = tenantId, userId = userId)
        agentDetailRevocationWakeHub.notifyUser(tenantId = tenantId, userId = userId)
        val installed = installedWorkspaceObservationRef.get()
        return if (installed != null) {
            installed.revokeUser(tenantId = tenantId, userId = userId)
        } else {
            workspaceObservationHost.revokeUser(tenantId = tenantId, userId = userId)
        }
    }

    /**
     * Revokes and awaits teardown of all shared U12 observers for a verified deleted [tenantId].
     */
    suspend fun revokeWorkspaceTenant(tenantId: TenantId): Int {
        installedAgentStateObservationRef.get()?.notifyTenantAccessChanged(tenantId)
        agentDetailRevocationWakeHub.notifyTenant(tenantId)
        val installed = installedWorkspaceObservationRef.get()
        return if (installed != null) {
            installed.revokeTenant(tenantId)
        } else {
            workspaceObservationHost.revokeTenant(tenantId)
        }
    }

    /**
     * Idempotent, zero-I/O worker admission gate split out from [beginDrain].
     * Closes new worker claims, schedules, OAuth refresh sweeps, and consumer loops without
     * shutting down the API in `All` mode or cancelling unrelated in-flight turns.
     */
    fun closeWorkerAdmission() {
        val (shouldClose, currentStorage) = synchronized(drainLock) {
            if (workerAdmissionClosed) {
                false to null
            } else {
                workerAdmissionClosed = true
                true to storage
            }
        }
        if (!shouldClose) return
        workerDrainSignal.value = true
        currentStorage?.beginScheduleDrain()
    }

    fun beginDrain() {
        synchronized(drainLock) {
            draining = true
        }
        closeWorkerAdmission()
        workspaceObservationHost.beginDrain()
        apiProjectionRuntimeRef.get()?.detailInvalidations?.close()
        consumers?.cancel()
        recoveryCoordinator.get()?.requestImmediateCheck()
    }

    private fun ensureAdmission() {
        if (draining) throw BackendStopping()
        checkAdmission()
    }

    private fun ensureWorkerAdmission() {
        if (draining || workerAdmissionClosed) throw BackendStopping()
        checkAdmission()
    }

    private fun ensureWorkerExecutionAdmission(): LiveObservationGeneration =
        ensureChannelAdmission(::ensureWorkerAdmission, recoveryGate, CloudAdmissionChannel.WorkerExecution)

    private fun ensureWatchdogAdmission(): LiveObservationGeneration =
        ensureChannelAdmission(::ensureWorkerAdmission, recoveryGate, CloudAdmissionChannel.Watchdog)

    private suspend fun drainTurns() {
        val turns = executions ?: return
        // Only consumers create root turns. Keep existing turns and their renewal jobs alive.
        val finished = withTimeoutOrNull(config.turnDrainTimeoutMs) {
            checkNotNull(consumers).coroutineContext.job.join()
            turns.complete()
            turns.join()
        }
        if (finished == null) {
            serverLogger.warn { "Turn drain timed out; cancelling remaining turns for recovery." }
            turns.cancel()
        }
    }

    override suspend fun close() = close(null)

    suspend fun close(failure: Throwable?) {
        beginDrain()
        var projectionRuntime: CloudApiProjectionRuntime? = null
        closeBackendResources(failure,
            { detachStorageHandoff?.close() },
            {
                coroutineScope {
                    launch { storage?.shutdownSessions() }
                    launch { drainApi() }
                    drainTurns()
                }
            },
            { executions?.cancel() }, { executions?.join() },
            {
                installedWorkspaceObservationRef.getAndSet(null)
                workspaceObservationHost.close()
            },
            { agentDetailObservationServiceRef.set(null) },
            { agentDetailAcpOptionsRevisionSourceRef.set(null) },
            { installedAgentStateObservationRef.getAndSet(null)?.close() },
            {
                projectionRuntime = apiProjectionRuntimeRef.getAndSet(null)
                projectionRuntime?.detailInvalidations?.close()
            },
            { projectionRuntime?.resourceScheduler?.close() },
            { projectionRuntime?.personalPump?.close() },
            { recoveryCoordinator.getAndSet(null)?.close() },
            { projectionRuntime?.liveChangeReader?.close() },
            { backgroundScope.cancelAndJoin() },
            { bridges?.close() }, { notificationSource.onFact = null }, { notifications?.closeAndJoin() },
            { webPush?.closeAndJoin() },
            { frontendHooks?.closeAndJoin() }, { manager?.close() }, { remoteService?.close() }, closeHub, closeApi,
            { smtpDelivery?.close() }, { probe?.close() }, { terminalStore?.close() }, { cliAssetService?.close() },
            { storage?.closeAndDrain() }, { persistenceScope.cancelAndJoin() }, { notificationSource.close() },
            { providerManager?.close() }, { commitHints?.closeAndJoin() }, { owner.cancelAndJoin() },
            { projectionWriteSink.getAndSet(null)?.close() }, { client?.close() }, { loginClient?.close() },
        )
    }

    suspend fun <R> assemble(block: suspend CoroutineScope.(CloudBackendHandle) -> R): R {
        ensureAdmission()
        if (role.runsWorker) {
            detachStorageHandoff = database.registerStorageHandoffListener(::closeWorkerAdmission)
        }
        check(projectionWriteSink.get() == null) {
            "CloudBackendAssembly already holds bound projection write sinks."
        }
        val projectionSink = bindCloudProjectionWriteSinks(database).also { handle ->
            if (!projectionWriteSink.compareAndSet(null, handle)) {
                handle.close()
                error("CloudBackendAssembly already holds bound projection write sinks.")
            }
        }
        validateRedisKeyRootsContract(
            actual = config.redisKeyRoots(),
            requireEnvTerminal = true,
            expectedOrderRoots = config.expectedOrderRedisRoots,
        )
        val namespace = config.commandAdmissionNamespace
        val hints = bindCloudCommitHints(
            database, sharedRedis, namespace, runsWorker = role.runsWorker, runsApi = role.runsApi,
        ).also { commitHints = it }
        val bus = sharedRedis.bus
        val onRevoked = authRevocationPublisher(sharedRedis, namespace)
        val tokenStore = PostgresAuthTokenStore(database, onRevoked = onRevoked)
        val environmentStore = PostgresEnvironmentStore(database, onRevoked = onRevoked)
        val mcpObserver = if (role.runsApi) PostgresMcpAuthorizingObserver.open(database, sharedRedis, namespace) else null
        val unified = PostgresUnifiedSettingsStore.open(database) { checkNotNull(providerManager) }
        val login = OpenAiLoginClient().also { loginClient = it }
        val api = createClient().also { client = it }
        val providers = ProviderManager(
            backgroundScope, PostgresProviderStore(
                database, sharedRedis, namespace, externalChanges = hints.providerChanges,
                fallbackResyncInterval = kotlin.time.Duration.INFINITE, // Manager owns the 30s resync.
            ),
            bindSettings = unified::bind, loginClient = login, openAiClient = api,
            listModels = { id, protocol, extras, snapshot ->
                listModels(id, protocol, extras, snapshot, ::ProviderCatalogSnapshot)
            },
            enableOAuthRefreshLoop = role.runsWorker,
            onStorageHandoff = { if (role.runsWorker) closeWorkerAdmission() },
        ).also { providerManager = it; it.start() }
        val shellStore = PostgresEnvironmentShellStore(database, Clock.System)
        val shellCatalog = shellStore.catalog(shellProbe(environmentBridge::currentHub))
        val resolvedBackendUrl = AtomicReference(config.publicBaseUrl?.trim()?.takeIf(String::isNotEmpty)
            ?.let { parseNormalizedBackendEndpoint(it).httpBaseUrl }.orEmpty())
        val effectiveRegistry = AgentCliCredentialRegistry(
            RedisAgentCliCredentialStore(sharedRedis, namespace, database), java.util.UUID.randomUUID().toString(),
        )
        val environmentAuth = CloudEnvironmentAuth(sharedRedis, tokenStore, namespace)
        val previousBridgeDatabase = environmentBridge.currentDatabase()
        val activeHub = EnvironmentConnectionHub(
            auth = environmentAuth,
            injector = CloudEnvironmentInjector(effectiveRegistry, config.environmentHub, resolvedBackendUrl::get, environmentAuth),
            onRevoked = OnEnvironmentRevoked { caller, owner, id ->
                environmentStore.revokeEnvironmentAndTokens(caller, owner, id, tokenStore)
            },
            environments = environmentStore,
            shellCatalog = shellCatalog,
            config = config.environmentHub,
            backendUrlProvider = resolvedBackendUrl::get,
            agentCliRegistry = effectiveRegistry,
            redis = sharedRedis, bus = bus, namespace = namespace, replicaId = effectiveRegistry.replicaId,
            enableTerminalOutputPull = true,
            turnKeyPrefix = config.turnKeyPrefix,
        )
        closeHub = {
            activeHub.channel.closeAdmission()
            effectiveRegistry.setRevocationListener(null)
            runCatching { effectiveRegistry.revokeOwnedEphemeral(effectiveRegistry.replicaId) }
                .onFailure { serverLogger.warn(it) { "Failed to revoke this replica's ephemeral CLI credentials." } }
            environmentBridge.attachDatabase(previousBridgeDatabase)
            activeHub.attachTerminalStore(null)
            try {
                activeHub.closeAll()
            } finally {
                activeHub.channel.onAcpEnvironmentDisconnected = null
                environmentBridge.detachHub(activeHub)
            }
        }
        activeHub.acp.bind(config.turnKeyPrefix)
        val environmentConnectStore = activeHub.channel.inventory
        val environmentTerminalStore = RedisEnvironmentTerminalStore(
            redis = sharedRedis, bus = bus, namespace = config.envTerminalKeyPrefix,
            inventory = environmentConnectStore,
            database = database,
            outputPullPort = activeHub.terminalOutputPullPort,
        ).also { terminalStore = it }
        environmentBridge.attachHub(activeHub, resolvedBackendUrl::get)
        environmentBridge.attachDatabase(database)
        activeHub.attachTerminalStore(environmentTerminalStore)
        backgroundScope.launch(CoroutineName("cloud-environment-directory")) {
            environmentConnectStore.observeEnvironmentDirectory()
        }
        val acpConfigStore = PostgresAcpClientConfigStore(database)
        lateinit var sessionStore: PostgresKodexSessionRepository
        val acpEnvironments = HubAcpEnvironmentBridgeProvider(
            environmentBridge::currentMount,
            environments = environmentBridge.getEnvironmentsFlow(),
        )
        val acpUsage = AcpAccountUsageStore(persistenceScope, acpConfigStore::bindClientConfig, HubAcpEnvironmentUsagePort(
            environmentBridge.runtimeEnvironmentsFlow(), environmentBridge::currentMount, { environmentBridge.currentHub()?.usageProbe },
        ))
        val acpClientConfigService = AcpClientConfigService(
            persistenceScope, acpConfigStore, acpEnvironments, acpUsage, probe = ::probeAcpConfigOptions,
        )
        val storageForAgent: suspend (AgentId) -> PostgresAgentStorage = { agentId ->
            sessionStore.openAgentStorage(agentId) {} ?: throw NoSuchElementException("Agent $agentId does not exist.")
        }
        val executionAdmission = cloudExecutionAdmission(environmentBridge, providers, acpClientConfigService::bindClientConfig)
        val clock = Clock.System
        val acpBridges = AcpBridgeQueries(acpEnvironments, acpClientConfigService, database::activeAgentOwner, storageForAgent)
        bridges = acpBridges
        activeHub.channel.onAcpEnvironmentDisconnected = acpBridges::onEnvironmentDisconnected
        val execution = if (role.runsWorker) createLlmProvider(
            configService = acpClientConfigService,
            environments = acpEnvironments,
            acpCalls = acpEnvironments,
            injectKodexSystemPrompt = config.injectKodexSystemPrompt,
            client = api,
            providerResolver = { providers.execution(currentUser()).resolveLlmExecutionTarget(it) },
            geminiProviderResolver = { providers.execution(currentUser()).resolveGeminiExecutionTarget(it) },
            activeOwner = database::activeAgentOwner,
            admission = executionAdmission,
            clock = clock,
        ) else null
        val buildWorkerAgentRuntime: (
            suspend (
                owner: UserContext,
                agentStorage: MutableKodexAgentStorage,
                isSubagent: Boolean,
                loadAgentPath: suspend (AgentId) -> List<AgentId>,
                readAgentState: suspend (AgentId) -> AgentState?,
                wakeupConditionalStart: Boolean,
                verifyBeforeStart: suspend () -> Unit,
            ) -> AgentRuntime
        )? = execution?.let { llm ->
            val writer = checkNotNull(turnStreaming)
            val executionHooks = CloudExecutionReconfigureHooks(database::terminalAuthFloor, environmentBridge, acpBridges)
            suspend { user, agentStorage, isSubagent, loadAgentPath, readAgentState, wakeupConditionalStart, verifyBeforeStart ->
                val contextSources = unified.read(user).contextSources()
                buildMasterAgentRuntime(
                    storage = agentStorage,
                    dependencies = KodexAgentDependencies(
                        llm = llm,
                        inspectBoundTerminal = environmentBridge::inspectBoundTerminal,
                        contextSources = contextSources.settings,
                        customContextRoots = contextSources.customRoots,
                        clock = clock,
                        turnStore = turnStore,
                        loadAgentPath = loadAgentPath,
                        readAgentState = readAgentState,
                        availableShellsProvider = { readAvailableShellNames(shellCatalog, it) },
                        toolSetFactory = { openedStorage, deps, invocation ->
                            environmentBridge.createRemoteToolSet(openedStorage, invocation, deps.clock)
                        },
                        cwdEnvironmentName = environmentBridge::cwdEnvironmentName,
                        workspaceMount = environmentBridge::currentMount,
                    ),
                    recoverInterruptedTurns = true,
                    turnStreamSink = writer,
                    turnNotificationCallbacks = notificationSource,
                    executionReconfigureHooks = executionHooks,
                    isSubagent = isSubagent,
                    wakeupConditionalStart = wakeupConditionalStart,
                    verifyBeforeStart = verifyBeforeStart,
                )
            }
        }
        val runtimeFactory = buildWorkerAgentRuntime?.let { buildRuntime ->
            ownerBoundAgentRuntimeFactory(database::activeAgentOwner) { user, agentStorage, isSubagent, loadAgentPath, readAgentState, verifyBeforeStart ->
                ensureWorkerExecutionAdmission()
                buildRuntime(
                    user,
                    agentStorage,
                    isSubagent,
                    loadAgentPath,
                    readAgentState,
                    config.turnManagedRetention,
                ) {
                    ensureWorkerExecutionAdmission()
                    verifyBeforeStart()
                    ensureWorkerExecutionAdmission()
                }
            }
        }
        val freshRuntimeFactory = buildWorkerAgentRuntime?.let { buildRuntime ->
            ownerBoundAgentRuntimeFactory(database::activeAgentOwner) { user, agentStorage, isSubagent, loadAgentPath, readAgentState, verifyBeforeStart ->
                ensureWorkerExecutionAdmission()
                buildRuntime(
                    user,
                    agentStorage,
                    isSubagent,
                    loadAgentPath,
                    readAgentState,
                    false,
                ) {
                    ensureWorkerExecutionAdmission()
                    verifyBeforeStart()
                    ensureWorkerExecutionAdmission()
                }
            }
        }
        val persistence = openCloudStorage(
            persistenceScope, database, turnStore, clock, runtimeFactory,
            checkAdmission = ::ensureAdmission,
            redis = sharedRedis,
            environments = { environmentConnectStore.snapshot(currentUser()) },
            acpClientConfigService = acpClientConfigService, acpUsage = acpUsage, acpBridges = acpBridges,
            sharedHints = hints,
            sharedProjectionWriteSink = projectionSink,
            onStorageHandoff = { if (role.runsWorker) closeWorkerAdmission() },
        ).also {
            val alreadyClosed = synchronized(drainLock) {
                storage = it
                draining || workerAdmissionClosed
            }
            if (alreadyClosed) it.beginScheduleDrain()
        }
        sessionStore = persistence.sessions
        val removal = CloudMembershipRuntime(database, turnStore, effectiveRegistry, acpBridges, persistence::refreshAfterMemberRemoval,
            activeHub.channel::reverifyActiveConnections)
        val users = PostgresUserTenantStore(database, removal, onRevoked)
        val adminStore = PostgresAdminStore(database, clock)
        val membership = TenantMembershipService(users, removal)
        if (role.runsWorker) backgroundScope.launch(CoroutineName("cloud-member-removal-recovery")) {
            /**
             * Runs one recovery scan stage and logs only recoverable [PostgresFailure] errors.
             *
             * @return the scan result, or `null` only when this scan hit a recoverable [PostgresFailure].
             */
            suspend fun <T : Any> scanOrWarn(stage: String, scan: suspend () -> T): T? {
                currentCoroutineContext().ensureActive()
                return try {
                    scan()
                } catch (handoff: StorageHandoff) {
                    throw handoff
                } catch (failure: PostgresFailure) {
                    val recoverable = when (failure.kind) {
                        PostgresErrorKind.LockNotAvailable,
                        PostgresErrorKind.QueryCanceled,
                        PostgresErrorKind.SerializationFailure,
                        PostgresErrorKind.DeadlockDetected,
                        -> true
                        PostgresErrorKind.ConnectionException -> when (failure.sqlState) {
                            null, "08000", "08001", "08003", "08006", "08007",
                            "57P01", "57P02", "57P03", "57P05", "53300",
                            -> true
                            else -> false
                        }
                        PostgresErrorKind.Other -> when (failure.sqlState) {
                            "57P01", "57P02", "57P03", "57P05", "53300" -> true
                            else -> false
                        }
                        else -> false
                    }
                    if (!recoverable) throw failure
                    currentCoroutineContext().ensureActive()
                    serverLogger.warn(failure.forDiagnosticLog()) {
                        "$stage recovery scan failed with recoverable ${failure.kind}/${failure.sqlState ?: "none"}; retrying next sweep."
                    }
                    null
                }
            }
            suspend fun awaitDelayOrDrain(duration: Duration) {
                if (draining || workerAdmissionClosed || !duration.isPositive()) return
                withTimeoutOrNull(duration) { workerDrainSignal.first { it } }
            }
            val wakeups = Channel<Unit>(Channel.CONFLATED)
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                hints.memberRemovalWakeups.collect {
                    if (role.runsApi) {
                        installedAgentStateObservationRef.get()?.notifyMemberRemovalsPending()
                        agentDetailRevocationWakeHub.notifyAllSubscribers()
                    }
                    wakeups.trySend(Unit)
                }
            }
            val drainWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                workerDrainSignal.first { it }
                collector.cancel()
                wakeups.trySend(Unit)
            }
            try {
                while (!draining && !workerAdmissionClosed) {
                    currentCoroutineContext().ensureActive()
                    wakeups.tryReceive()
                    val started = TimeSource.Monotonic.markNow()
                    val memberResult = scanOrWarn("member removal") {
                        membership.resumeRemovals(shouldStop = { draining || workerAdmissionClosed })
                    }
                    if (draining || workerAdmissionClosed) break
                    val finishedTenants = scanOrWarn("tenant deletion") {
                        adminStore.finishPendingTenantDeletions(shouldStop = { draining || workerAdmissionClosed })
                    }
                    if (finishedTenants != null) {
                        for (finished in finishedTenants) {
                            broadcastTenantDeletionInvalidation(sharedRedis, namespace, finished, activeHub.owners)
                            if (role.runsApi) {
                                try {
                                    revokeWorkspaceTenant(finished.tenantId)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    serverLogger.warn(failure.forDiagnosticLog()) {
                                        "Failed to revoke workspace observers after tenant deletion for tenant ${finished.tenantId.value}."
                                    }
                                }
                            }
                        }
                    }
                    if (draining || workerAdmissionClosed) break
                    val sweepFailed = memberResult == null || finishedTenants == null
                    if (sweepFailed) {
                        // Preserve the full failure backoff interval when either scan hit a recoverable failure.
                        awaitDelayOrDrain(1.minutes)
                    } else {
                        withTimeoutOrNull(1.minutes) { wakeups.receive() }
                        if (draining || workerAdmissionClosed) break
                        awaitDelayOrDrain(5.seconds - started.elapsedNow())
                    }
                }
            } catch (_: StorageHandoff) {
                closeWorkerAdmission()
            } finally {
                withContext(NonCancellable) {
                    drainWatcher.cancel()
                    collector.cancel()
                    drainWatcher.join()
                    collector.join()
                    wakeups.close()
                }
            }
        }
        val repository: KodexSessionRepository = sessionStore
        val waits = PostgresEventWaits(database, persistence.hints, environmentTerminalStore::pendingExits)
        val terminalEvents = PostgresTerminalEvents(database, waits)
        val hookStore = PostgresUserNotificationHookStore(database)
        val hooks = CloudNotificationHookDispatcher(
            parentScope = owner,
            hooks = hookStore,
            ownerOf = database::activeAgentOwner,
            agents = repository,
            executeHook = activeHub::executeBackendHook,
        ).also { notifications = it; it.start() }
        val pushStore = PostgresWebPushSubscriptionStore(database)
        val pushService = webPushConfig?.let { pushConfig ->
            CloudWebPushService(
                config = pushConfig,
                store = pushStore,
                ownerOf = database::activeAgentOwner,
                sessions = repository,
            ).also { webPush = it; it.start() }
        }
        notificationSource.onFact = { fact ->
            submitNotification("hook", fact) { hooks.submit(fact) }
            if (fact is TurnFact.AskCreated) {
                pushService?.enqueueAskCreated(fact)
                if (onQuestionAskedFact != null) {
                    submitNotification("web push callback", fact) { onQuestionAskedFact(fact) }
                }
            }
        }
        val isDraining = { draining || !activeHub.channel.isAcceptingConnections }
        hubDrainCheck = { !activeHub.channel.isAcceptingConnections }
        val unavailable = {
            isDraining() ||
                fatal.get() != null ||
                !recoveryGate.isAdmissionOpen() ||
                runCatching { persistence.ensureAdmission() }.isFailure
        }
        val onTurnSettled: suspend (AgentId, AgentTurnSettlement) -> Unit = { agentId, settlement ->
            settlement.updatedHead?.let { head -> persistence.notifyTurnAskWithdrawn(agentId, head) }
        }
        val effectiveWakeupSource: TurnWakeupSource? = if (role.runsWorker) {
            turnWakeupSource?.let { source ->
                RecoveryGatedTurnWakeupSource(
                    delegate = source,
                    recoveryGate = recoveryGate,
                    ensureWorkerAdmission = ::ensureWorkerExecutionAdmission,
                )
            }
        } else null
        val workerReady: (suspend () -> Boolean)? = if (role.runsWorker) {
            {
                !workerAdmissionClosed &&
                    recoveryGate.isAdmissionOpen() &&
                    effectiveWakeupSource?.isReady == true &&
                    !persistence.runnerFailure.isCompleted
            }
        } else null
        fun createRecoveryStartupContext(
            liveReader: LiveChangeReader?,
            detailInvalidations: AgentDetailInvalidationDispatcher?,
            agentStateHintBridge: AgentStateProcessHintBridge?,
        ): CloudTurnRecoveryStartupContext =
            CloudTurnRecoveryStartupContext(
                role = role,
                gate = recoveryGate,
                scope = backgroundScope,
                database = database,
                turnStore = turnStore,
                persistence = persistence,
                activeHub = activeHub,
                onTurnSettled = onTurnSettled,
                isDraining = isDraining,
                ensureLifecycleAdmission = ::ensureAdmission,
                liveChangeReader = liveReader,
                detailInvalidations = detailInvalidations,
                agentStateHintBridge = agentStateHintBridge,
                onCoordinatorEvent = composeCoordinatorEventFanout(
                    liveChangeReader = liveReader,
                    detailInvalidations = detailInvalidations,
                    agentStateHintBridge = agentStateHintBridge,
                ),
            )
        suspend fun createRecoveryRuntime(
            targetAgentId: AgentId,
            expectedOwner: UserContext,
            verifyRecovery: suspend () -> Unit,
        ): AgentRuntime? {
            check(role.runsWorker) {
                "Recovery cancelling runtime is only available on worker-enabled processes."
            }
            val buildRuntime = checkNotNull(buildWorkerAgentRuntime) {
                "Worker execution runtime builder is unavailable."
            }
            suspend fun ensureRecoveryLifecycleAndFence() {
                currentCoroutineContext().ensureActive()
                ensureAdmission()
                persistence.ensureAdmission()
                verifyRecovery()
                currentCoroutineContext().ensureActive()
            }
            suspend fun resolveRecoveryOwner(id: AgentId): UserContext? {
                if (id != targetAgentId) return null
                val caller = currentUserOrNull()
                if (caller != null && caller != expectedOwner) {
                    if (caller.tenantId != expectedOwner.tenantId) return null
                    val callerDecision = database.reviewAgentTarget(id, AgentAction.Control)
                    if (callerDecision !is AgentAccessDecision.Allowed || callerDecision.owner != expectedOwner) {
                        return null
                    }
                }
                val activeOwner = withContext(userContextElement(expectedOwner)) {
                    database.activeAgentOwner(id)
                } ?: return null
                if (activeOwner != expectedOwner) return null
                val ownerDecision = withContext(userContextElement(expectedOwner)) {
                    database.reviewAgentTarget(id, AgentAction.Control)
                }
                return if (ownerDecision is AgentAccessDecision.Allowed && ownerDecision.owner == expectedOwner) {
                    expectedOwner
                } else {
                    null
                }
            }
            ensureRecoveryLifecycleAndFence()
            val verifiedOwner = resolveRecoveryOwner(targetAgentId) ?: return null
            val opened = withContext(userContextElement(verifiedOwner)) {
                val record = sessionStore.getAgentRecord(targetAgentId) ?: return@withContext null
                val openedStorage = sessionStore.openAgentStorage(targetAgentId) {
                    ensureAdmission()
                    persistence.ensureAdmission()
                } ?: return@withContext null
                check(openedStorage.agentId == targetAgentId) {
                    "Opened storage agentId ${openedStorage.agentId.value} did not match target ${targetAgentId.value}."
                }
                record to openedStorage
            } ?: return null
            val (record, openedStorage) = opened
            val factory = ownerBoundAgentRuntimeFactory({ id -> resolveRecoveryOwner(id) }) { owner, agentStorage, isSubagent, loadAgentPath, readAgentState, verifyOwnerBeforeStart ->
                ensureRecoveryLifecycleAndFence()
                check(owner == verifiedOwner) {
                    "Recovery runtime owner drifted for agent ${targetAgentId.value}."
                }
                buildRuntime(
                    owner,
                    agentStorage,
                    isSubagent,
                    loadAgentPath,
                    readAgentState,
                    false,
                ) {
                    ensureRecoveryLifecycleAndFence()
                    verifyOwnerBeforeStart()
                    ensureRecoveryLifecycleAndFence()
                }
            }
            val runtime = factory.create(
                storage = openedStorage,
                isSubagent = record.parentAgentId != null,
                loadAgentPath = { id -> sessionStore.getAgentAncestry(id) },
                readAgentState = sessionStore::readAgentState,
            )
            return RecoveryCancellingOnlyAgentRuntime(
                delegate = runtime,
                ensureBeforeSettle = { ensureRecoveryLifecycleAndFence() },
            )
        }
        val freshTurnRuntimeOpener: CloudFreshTurnRuntimeOpener? = freshRuntimeFactory?.let { freshFactory ->
            CloudFreshTurnRuntimeOpener { agentId ->
                ensureWorkerExecutionAdmission()
                val record = sessionStore.getAgentRecord(agentId) ?: return@CloudFreshTurnRuntimeOpener null
                try {
                    val openedStorage = sessionStore.openAgentStorage(agentId) {
                        ensureAdmission()
                        persistence.ensureAdmission()
                    } ?: return@CloudFreshTurnRuntimeOpener null
                    freshFactory.create(
                        storage = openedStorage,
                        isSubagent = record.parentAgentId != null,
                        loadAgentPath = { id -> sessionStore.getAgentAncestry(id) },
                        readAgentState = sessionStore::readAgentState,
                    )
                } catch (_: NoSuchElementException) {
                    null
                }
            }
        }
        suspend fun bindTurnRecovery(
            liveReader: LiveChangeReader? = null,
            detailInvalidations: AgentDetailInvalidationDispatcher? = null,
            agentStateHintBridge: AgentStateProcessHintBridge? = null,
        ) {
            check(turnRecoveryBound.compareAndSet(false, true)) {
                "CloudTurnRecoveryCoordinator has already been bound for this CloudBackendAssembly."
            }
            val startupContext = createRecoveryStartupContext(
                liveReader = liveReader,
                detailInvalidations = detailInvalidations,
                agentStateHintBridge = agentStateHintBridge,
            )
            val customBinder = onBindTurnRecovery
            if (customBinder != null) {
                customBinder(startupContext)
                return
            }
            val settler = if (role.runsWorker) {
                startupContext.prioritySettler { agentId, owner, verifyRecovery ->
                    createRecoveryRuntime(agentId, owner, verifyRecovery)
                }
            } else {
                null
            }
            val operations = startupContext.recoveryOperations(settler)
            ensureAdmission()
            val coordinator = bindCloudTurnRecoveryCoordinator(
                context = startupContext,
                operations = operations,
                onEvent = startupContext.onCoordinatorEvent,
                awaitInitialAttempt = false,
            )
            if (!recoveryCoordinator.compareAndSet(null, coordinator)) {
                withContext(NonCancellable) { coordinator.close() }
                error("CloudBackendAssembly already holds a bound turn recovery coordinator.")
            }
            if (draining) {
                recoveryCoordinator.getAndSet(null)?.let { bound ->
                    withContext(NonCancellable) { bound.close() }
                }
                throw BackendStopping()
            }
        }
        suspend fun activateApiLiveObservationAndTurnRecovery() {
            check(role.runsApi) {
                "API projection runtime is only available on API-enabled processes."
            }
            ensureAdmission()
            check(apiProjectionRuntimeBound.compareAndSet(false, true)) {
                "API projection runtime has already been bound for this CloudBackendAssembly."
            }
            val detailDispatcher = AgentDetailInvalidationDispatcher()
            val agentStateObservation = createCloudAgentStateObservation(
                database = database,
                turnStore = turnStore,
                recoveryGate = recoveryGate,
                commitHints = hints,
                isDraining = { draining || hubDrainCheck() },
            )
            val liveReader = LiveChangeReader(
                scope = backgroundScope,
                gate = recoveryGate,
                database = database,
                turnStore = turnStore,
                pgBindingReader = PostgresLiveTurnBindings(
                    database = database,
                    dispatcher = database.ioDispatcher,
                ),
                dispatcher = database.ioDispatcher,
            )
            var personalPump: PersonalProjectionPump? = null
            var resourceScheduler: TenantResourceScheduler? = null
            var publishedRuntime: CloudApiProjectionRuntime? = null
            var publishedWorkspace: InstalledWorkspaceObservation? = null
            var publishedAgentState: InstalledAgentStateObservation? = null
            var publishedAgentDetail: AgentDetailObservationService? = null
            try {
                liveReader.start()
                if (draining || hubDrainCheck()) {
                    throw BackendStopping()
                }
                agentStateObservation.start(backgroundScope)
                if (draining || hubDrainCheck()) {
                    throw BackendStopping()
                }
                bindTurnRecovery(
                    liveReader = liveReader,
                    detailInvalidations = detailDispatcher,
                    agentStateHintBridge = agentStateObservation.hintBridge,
                )
                if (draining || hubDrainCheck()) {
                    throw BackendStopping()
                }
                val createdPersonalPump = PersonalProjectionPump(
                    parentScope = backgroundScope,
                    database = database,
                    gate = recoveryGate,
                    liveReader = liveReader,
                    turnStore = turnStore,
                    commitHints = hints,
                    isDraining = isDraining,
                    dispatcher = database.ioDispatcher,
                )
                personalPump = createdPersonalPump
                if (draining) {
                    throw BackendStopping()
                }
                val createdResourceScheduler = TenantResourceScheduler(
                    parentScope = backgroundScope,
                    reader = ResourceProjectionReader(
                        database = database,
                        dispatcher = database.ioDispatcher,
                    ),
                    hints = hints,
                    isDraining = isDraining,
                )
                resourceScheduler = createdResourceScheduler
                if (draining) {
                    throw BackendStopping()
                }
                val runtime = CloudApiProjectionRuntime(
                    liveChangeReader = liveReader,
                    personalPump = createdPersonalPump,
                    resourceScheduler = createdResourceScheduler,
                    detailInvalidations = detailDispatcher,
                )
                if (!apiProjectionRuntimeRef.compareAndSet(null, runtime)) {
                    error("CloudBackendAssembly already holds a bound API projection runtime.")
                }
                publishedRuntime = runtime
                if (draining) {
                    throw BackendStopping()
                }
                val installedWorkspace = installCloudWorkspaceObservation(
                    hostSlot = workspaceObservationHost,
                    scope = backgroundScope,
                    database = database,
                    acpClientConfigService = acpClientConfigService,
                    isDraining = { draining || hubDrainCheck() },
                    clock = clock,
                )
                if (!installedWorkspaceObservationRef.compareAndSet(null, installedWorkspace)) {
                    withContext(NonCancellable) { installedWorkspace.close() }
                    error("CloudBackendAssembly already holds an installed WorkspaceObservationGateway.")
                }
                publishedWorkspace = installedWorkspace
                if (draining || hubDrainCheck()) {
                    throw BackendStopping()
                }
                if (!installedAgentStateObservationRef.compareAndSet(null, agentStateObservation)) {
                    error("CloudBackendAssembly already holds an installed AgentStateObservationStream.")
                }
                publishedAgentState = agentStateObservation
                if (draining || hubDrainCheck()) {
                    throw BackendStopping()
                }
                val detailService = AgentDetailObservationService(
                    database = database,
                    turnStore = turnStore,
                    invalidationDispatcher = detailDispatcher,
                    acpOptionsRevisionSource = requireAgentDetailAcpOptionsRevisionSource(),
                    recoveryGate = recoveryGate,
                    revocationWakeSource = agentDetailRevocationWakeHub,
                    isDraining = { draining || hubDrainCheck() },
                )
                if (!agentDetailObservationServiceRef.compareAndSet(null, detailService)) {
                    error("CloudBackendAssembly already holds an installed AgentDetailObservationService.")
                }
                publishedAgentDetail = detailService
                if (draining || hubDrainCheck()) {
                    throw BackendStopping()
                }
            } catch (failure: Throwable) {
                publishedAgentDetail?.let { published ->
                    agentDetailObservationServiceRef.compareAndSet(published, null)
                }
                publishedAgentState?.let { published ->
                    installedAgentStateObservationRef.compareAndSet(published, null)
                }
                publishedWorkspace?.let { published ->
                    installedWorkspaceObservationRef.compareAndSet(published, null)
                }
                publishedRuntime?.let { published ->
                    apiProjectionRuntimeRef.compareAndSet(published, null)
                }
                closeBackendResources(
                    failure,
                    { workspaceObservationHost.close() },
                    { agentStateObservation.close() },
                    { detailDispatcher.close() },
                    { resourceScheduler?.close() },
                    { personalPump?.close() },
                    { recoveryCoordinator.getAndSet(null)?.close() },
                    { liveReader.close() },
                )
                throw failure
            }
        }
        fun startWorkers(): TurnWatchdog {
            synchronized(drainLock) { ensureWorkerAdmission() }
            return startCloudTurnWorkers(
                persistence = persistence,
                tokenStore = tokenStore,
                activeHub = activeHub,
                environmentTerminalStore = environmentTerminalStore,
                terminalEvents = terminalEvents,
                wakeupSource = checkNotNull(effectiveWakeupSource),
                freshRuntimeOpener = checkNotNull(freshTurnRuntimeOpener),
                onTurnSettled = onTurnSettled,
            )
        }
        CloudTelemetry.active()?.startActiveAgentsSampling(backgroundScope) { turnStore.listActiveAgents(null).size }
        CloudTelemetry.active()?.startCapacitySampling(backgroundScope, database)
        backgroundScope.launch(CoroutineName("cloud-instance-heartbeat")) {
            publishClusterInstanceHeartbeat(
                redis = sharedRedis,
                instanceId = activeHub.replicaId,
                role = role.wireValue,
                version = protocolVersion,
                clock = clock,
                isReady = { !unavailable() && (workerReady == null || effectiveWakeupSource?.isReady == true) },
                isDraining = isDraining,
                sseStreams = { subscriptionsRef.get()?.snapshot()?.open ?: 0 },
            )
        }
        if (!role.runsApi) {
            val listener = CloudWorkerProbeServer {
                runReadinessChecks(
                    isDraining = unavailable, checkPostgres = database::isReady, checkRedis = checkRedisReady,
                    checkTurnWakeupWorker = checkNotNull(workerReady),
                )
            }.also { probe = it }
            val port = listener.start(config.workerProbeHost, config.workerProbePort)
            bindTurnRecovery()
            val watchdog = startWorkers()
            return owner.block(CloudBackendHandle(port, false, activeHub.channel.backendInstanceId, activeHub, watchdog, effectiveRegistry))
        }

        // Only the API hosts OAuth, MCP, sessions and business transports.
        val mcpAuthorizing = checkNotNull(mcpObserver)
        backgroundScope.launch(CoroutineName("cloud-mcp-authorizing")) { mcpAuthorizing.observe() }
        val oauth = ProviderOAuth(providers, login)
        val mcpOAuth = owner.createMcpOAuthClient()
        val configurations = PostgresMcpServerStore.open(database, sharedRedis, namespace, mcpAuthorizing::notifyChanged)
        backgroundScope.launch(CoroutineName("cloud-mcp-configurations")) { configurations.observe() }
        val remote = owner.remoteMcpService(configurations.settings, configurations, mcpOAuth, environmentBridge.stdio, configurations.mcpRefresh)
            .also { remoteService = it }
        val mcp = owner.createMcpManager(
            store = configurations,
            service = remote,
            loginPreparer = mcpOAuth,
            authorizingServers = mcpAuthorizing.activeServers,
        ).also { manager = it }
        val mcpLogin = McpLogin(mcp, mcpOAuth)
        val catalogScope = owner.supervisorChildScope(database.ioDispatcher)
        val invocations = InvocationVerifierPort { agentId, invocationId ->
            val hub = environmentBridge.currentHub() ?: return@InvocationVerifierPort false
            val liveness = CloudAgentCliHostLiveness(
                database, hub::activeGeneration, sessionStore.turnStore, acpBridges, environmentBridge.currentTerminalStore(),
            )
            hub.agentCliRegistry.hasLiveInvocation(agentId, invocationId, liveness)
        }
        val admission = CloudAdmission(owner, persistence::ensureAdmission)
        val catalogAdmission = CloudAdmission(catalogScope, persistence::ensureAdmission)
        val checkApiControlAdmission: () -> Unit = {
            ensureApiControlAdmission(persistence::ensureAdmission, recoveryGate)
        }
        val apiControlTurnStore: TurnStore = RecoveryGatedApiControlTurnStore(
            delegate = turnStore,
            ensureApiControlAdmission = checkApiControlAdmission,
        )
        // Session repository implements AgentControlTargetPort; PostgresDatabase supplies agentLocks.
        val controls = AgentControlSubmission(agents = repository, store = apiControlTurnStore, checkAdmission = checkApiControlAdmission)
        val caller = CallerContextPort {
            currentCoroutineContext()[AuthenticatedAgentCaller]?.let { AuthenticatedCaller(it.agentId, it.invocationId) }
        }
        val environments = suspend { admission.read { environmentBridge.getEnvironments() } }
        val titleStructuredOutput = TitleStructuredOutput { target, instructions, input, schemaName, schema, decode, beforeSend ->
            createStructuredOutput(
                client = api,
                providerResolver = { id ->
                    (target.executionTarget as? SessionTitleExecutionTarget.Responses)
                        ?.target?.takeIf { it.providerId == id }
                },
                geminiProviderResolver = { id ->
                    (target.executionTarget as? SessionTitleExecutionTarget.Gemini)
                        ?.target?.takeIf { it.providerId == id }
                },
            ).structuredOutput(
                config = target.config,
                instructions = instructions,
                input = input,
                schemaName = schemaName,
                schema = schema,
                decode = decode,
                beforeSend = beforeSend,
            )
        }
        val titles = OpenAiSessionTitleGenerator(titleStructuredOutput) {
            providers.execution(currentUser()).resolveSessionTitleTarget()
        }
        val sessions = SessionOperations(
            repository, invocations,
            creation = AgentCreationResolver.withCreationDefaults(
                defaults = {
                    val user = currentUser()
                    unified.bind(user).newSessionSettings { providerId ->
                        providers.execution(user).resolveCreationCatalog(providerId)
                    }
                },
                resolveCatalogWithIdentity = { providerId ->
                    providers.execution(currentUser()).resolveCreationCatalogWithStore(providerId)?.let {
                        CreationCatalogHandle(it.entry, it.store)
                    }
                },
                revalidateCatalog = { providerId, identity ->
                    val store = identity as? OpenAiModelCatalogStore
                    if (store == null) null else providers.execution(currentUser()).revalidateCreationCatalog(providerId, store)
                },
                acpClientLookup = AcpClientConfigLookup { acpClientConfigService.bindClientConfig(currentUser(), it) },
                environments = environments,
                cwdValidator = CwdValidatorPort { id, query ->
                    admission.read { EnvironmentFileSystem.validateDirectory(environmentBridge.currentHub()?.channel, id, query) }
                },
            ),
            reviewer = database::reviewAgentTarget,
            checkAdmission = checkApiControlAdmission,
            titleGeneration = SessionTitleGenerationConfig(
                backgroundScope = owner,
                readControls = turnStore::listControlsWithVersion,
                generator = SessionTitleGenerator { text, preparedTarget ->
                    val prepared = (preparedTarget as? CloudPreparedSessionTitleTarget)?.target
                        ?: return@SessionTitleGenerator SessionTitleGenerationResult.Rejected(
                            "The prepared session title target is unavailable.",
                        )
                    when (val result = titles.generateTitle(
                        userText = truncateSessionTitleInput(text),
                        target = prepared,
                    )) {
                        is OpenAiTitleResult.Rejected -> SessionTitleGenerationResult.Rejected(result.reason)
                        is OpenAiTitleResult.Generated -> sanitizeGeneratedSessionTitle(result.title)
                            ?.let { SessionTitleGenerationResult.Generated(it) }
                            ?: SessionTitleGenerationResult.Rejected("The generated title was invalid after normalization.")
                    }
                },
                resolveTarget = {
                    providers.execution(currentUser()).resolveSessionTitleTarget()?.let(::CloudPreparedSessionTitleTarget)
                },
                sanitizeFailure = Throwable::forDiagnosticLog,
            ),
        )
        val heads = turnStore.asTimelineHeadBus()
        val agent = AgentControlOperations(
            repository, apiControlTurnStore, controls, checkNotNull(streamingReader), invocations, caller, acpBridges, checkApiControlAdmission,
            environments = environments, headBus = heads, sessionTitles = sessions,
            reviewer = database::reviewAgentTarget,
        )
        agentDetailAcpOptionsRevisionSourceRef.set(agent.asDetailAcpOptionsRevisionSource())
        val asks = AskOperations(repository, heads, invocations, caller, checkAdmission = checkApiControlAdmission,
            reviewer = database::reviewAgentTarget) { receipt ->
            notificationSource.onAskUserCreated(receipt.agentId, receipt.revertClock, receipt.entry.askId)
        }
        return owner.serveCloudBackend(
            start = {
                require(protocolVersion.isNotBlank()) { "Business protocol version is required." }
                controls.observeEnqueue = CloudTelemetry.active()?.controlObserver
                val trustedProxies = validateTransportConfig(config)
                val emailVerificationMode = config.smtpConfigPath?.let { path ->
                    val smtpConfig = withContext(Dispatchers.IO) { loadSmtpConfig(path) }
                    try {
                        val delivery = SmtpDelivery(smtpConfig).also { smtpDelivery = it }
                        EmailVerificationMode.Enabled(smtpConfig.macKey, delivery)
                    } finally {
                        smtpConfig.macKey.fill(0)
                    }
                } ?: EmailVerificationMode.Disabled
                val commandAdmission = CloudCommandAdmission(sharedRedis, config.commandAdmissionNamespace)
                val cliAssetService = CloudCliAssetService(
                    parentScope = owner,
                    cliAssetsDir = config.cliAssetsDir?.let(::File),
                    releaseBaseUrl = config.cliReleaseBaseUrl,
                    version = CloudBackendBuildInfo.version,
                    businessProtocol = protocolVersion,
                ).also { this@CloudBackendAssembly.cliAssetService = it }
                val webAssets = withContext(Dispatchers.IO) { CloudWebAssetIndex.load(config) }
                val configureConnector = cloudBackendConnector(config)
                val auth = AuthService(
                    users, tokenStore, PostgresPasskeyStore(database), PostgresDeviceAuthStore(database),
                    activeHub.channel.backendInstanceId.value, RedisIpAttemptLimiter(sharedRedis, namespace, "password", 10, 5.minutes),
                )
                val emailVerification = EmailVerificationService(
                    mode = emailVerificationMode,
                    accountStore = PostgresEmailAccountStore(database),
                    auth = auth,
                    sendIpLimiter = RedisIpAttemptLimiter(
                        sharedRedis,
                        namespace,
                        EmailVerificationPolicy.SendIpBucket,
                        EmailVerificationPolicy.SendIpMaxAttempts,
                        EmailVerificationPolicy.SendIpWindowMinutes.minutes,
                    ),
                    verifyIpLimiter = RedisIpAttemptLimiter(
                        sharedRedis,
                        namespace,
                        EmailVerificationPolicy.VerifyIpBucket,
                        EmailVerificationPolicy.VerifyIpMaxAttempts,
                        EmailVerificationPolicy.VerifyIpWindowMinutes.minutes,
                    ),
                )
                val invitations = cloudTenantInvitations(database, sharedRedis, namespace, emailVerification)
                val terminalOperations = ScriptRunService(
                    HubTerminalEnvironment(activeHub), TerminalShellPort(shellCatalog.resolver::lowerLaunch),
                    environmentTerminalStore, terminalEvents,
                )
                val businessSubscriptions = CloudBusinessSubscriptions(owner, config).also {
                    subscriptionsRef.set(it)
                }
                val businessAuthentication = CloudBusinessAuthentication(
                    protocolVersion, config, trustedProxies, database, tokenStore, effectiveRegistry,
                    CloudAgentCliHostLiveness(database, activeHub::activeGeneration, turnStore, acpBridges, environmentTerminalStore),
                )
                val oauthAttemptStore = PostgresOAuthAttemptStore(
                    database = database,
                    oauth = oauth,
                    mcpLogin = mcpLogin,
                    backendBaseUrl = resolvedBackendUrl::get,
                    redis = sharedRedis,
                    namespace = config.commandAdmissionNamespace,
                    checkAdmission = persistence::ensureAdmission,
                    onMcpLiveChanged = mcpAuthorizing::notifyChanged,
                )

                effectiveRegistry.setRevocationListener { revokedIds ->
                    if (revokedIds.isEmpty()) return@setRevocationListener
                    businessSubscriptions.revokeAgentCli(revokedIds)
                    installedWorkspaceObservationRef.get()?.revocations?.onAgentCliCredentialsRevoked(revokedIds)
                    installedAgentStateObservationRef.get()?.notifyAgentCliCredentialsRevoked()
                    agentDetailRevocationWakeHub.notifyAllSubscribers()
                }
                val detachEnvTokenListener = activeHub.channel.inventory.addEnvironmentTokenRevocationListener { revokedIds ->
                    for (tokenId in revokedIds) {
                        businessSubscriptions.revokeDevice(tokenId)
                    }
                    installedWorkspaceObservationRef.get()?.revocations?.onDeviceTokensRevoked(revokedIds)
                    if (revokedIds.isNotEmpty()) {
                        installedAgentStateObservationRef.get()?.notifyDeviceTokenRevoked()
                        agentDetailRevocationWakeHub.notifyAllSubscribers()
                    }
                }

                val frontendErrorHookDispatcher = CloudFrontendErrorHookDispatcher(
                    parentScope = owner,
                    hooks = hookStore,
                    executeHook = activeHub::executeFrontendErrorHook,
                ).also { frontendHooks = it }
                val contextSourcesSnapshotStore = ContextSourcesSnapshotStore(
                    parentScope = owner,
                    clock = clock,
                )
                val contextSources = ContextSourcesService(
                    database = database,
                    repository = repository,
                    sharedSettings = { subject -> unified.read(subject).contextSources() },
                    environmentBridge = environmentBridge,
                    snapshotStore = contextSourcesSnapshotStore,
                    checkAdmission = persistence::ensureAdmission,
                )

                val engine = embeddedServer(
                    factory = Jetty,
                    configure = configureConnector,
                ) {
                    installCloudHttpCompletionTracking()
                    installTrustedForwardedHeaders(trustedProxies)
                    installCloudJsonAndStatusPages()
                    installCloudCallObservabilityAndCompression()
                    installCloudSecurityAndAuthPlugins(config, trustedProxies, database, tokenStore, effectiveRegistry)
                    installCloudBusinessProtocolGate(protocolVersion)
                    install(WebSockets) {
                        maxFrameSize = DefaultEnvironmentMaxFrameBytes.toLong()
                        timeout = 60.seconds
                        contentConverter = KotlinxWebsocketSerializationConverter(EnvironmentControlJson)
                    }

                    routing {
                        install(createRouteScopedPlugin("CloudAdmissionDrain") {
                            onCall { call ->
                                if (isDraining() && call.request.path() !in setOf("/healthz", "/readyz")) {
                                    call.respondNoStore(HttpStatusCode.ServiceUnavailable, CloudErrorResponse("Backend is draining."))
                                }
                            }
                        })
                        installCloudHttpRoutes(
                            protocolVersion = protocolVersion,
                            config = config,
                            sharedRedis = sharedRedis,
                            trustedProxies = trustedProxies,
                            database = database,
                            tokenStore = tokenStore,
                            agentCliRegistry = effectiveRegistry,
                            auth = auth,
                            membership = membership,
                            invitations = invitations,
                            admission = admission,
                            commandAdmission = commandAdmission,
                            activeHub = activeHub,
                            oauthAttempts = oauthAttemptStore,
                            onBrowserSessionRevoked = { sessionId ->
                                businessSubscriptions.revokeBrowser(sessionId)
                                installedWorkspaceObservationRef.get()?.revocations?.onBrowserSessionRevoked(sessionId)
                                installedAgentStateObservationRef.get()?.notifyBrowserSessionRevoked()
                                agentDetailRevocationWakeHub.notifyAllSubscribers()
                            },
                            checkRedisReady = checkRedisReady,
                            checkTurnWakeupWorkerReady = workerReady,
                            webAssets = webAssets,
                            isDraining = unavailable,
                        )
                        installCloudWebPushRoutes(
                            authentication = businessAuthentication,
                            config = config,
                            trustedProxies = trustedProxies,
                            store = pushStore,
                            push = webPushConfig,
                        )

                        installCloudEnvironmentConnectRoutes(
                            protocolVersion = protocolVersion,
                            config = config,
                            trustedProxies = trustedProxies,
                            connectStore = environmentConnectStore,
                            environmentAuth = environmentAuth,
                            cliAssets = cliAssetService,
                        )

                        route(BusinessHttpPrefix) {
                            val business = CloudBusinessRoutes(
                                this, businessAuthentication, businessSubscriptions, commandAdmission, database,
                                backendInstanceId = activeHub.channel.backendInstanceId.value,
                            )
                            val remoteFiles = CloudCliRemoteFileGateway(environmentBridge, admission)
                            val refreshMcpAuthorizing: suspend () -> Unit = { mcpAuthorizing.refresh() }
                            business.registerAccountAccessDomains(
                                auth, tokenStore, environmentConnectStore, config, trustedProxies,
                                membership, invitations, emailVerification, admission,
                                backendBaseUrl = resolvedBackendUrl::get,
                            ) { id ->
                                businessSubscriptions.revokeDevice(id)
                                installedWorkspaceObservationRef.get()?.revocations?.onDeviceTokenRevoked(id)
                                installedAgentStateObservationRef.get()?.notifyDeviceTokenRevoked()
                                agentDetailRevocationWakeHub.notifyAllSubscribers()
                                backgroundScope.launch(CoroutineName("device-token-revocation-close")) {
                                    activeHub.channel.disconnectRevokedToken(id)
                                }
                            }
                            business.registerGlobalDomains(
                                admission, catalogAdmission, sessions, persistence.scheduleService, providers, unified, hookStore,
                                acpClientConfigService, acpUsage, shellCatalog,
                                mcp, mcpLogin, oauth, configurations, environmentConnectStore, environmentBridge,
                                { controls.observeTurnErrors().flowOn(userContextElement(it)) }, frontendErrorHookDispatcher::enqueue,
                                persistence.catalog,
                                database = database,
                                agent = agent,
                                backendInstanceId = activeHub.channel.backendInstanceId.value,
                                refreshMcpAuthorizing = refreshMcpAuthorizing,
                            )
                            business.registerEnvironmentFileContent { activeHub }
                            business.registerAgentDomains(
                                agent, sessions, asks, contextSources,
                                CloudAgentCliSupport(
                                    database = database,
                                    admission = admission,
                                    environments = environmentConnectStore,
                                    environmentBridge = environmentBridge,
                                    providers = providers,
                                    executionAdmission = executionAdmission,
                                    readRootLifecycle = sessionStore::readRootLifecycle,
                                ),
                            )
                            business.registerObservationRoutes(
                                requireWorkspaceGateway = ::requireWorkspaceObservationGateway,
                                requireAgentStateStream = ::requireAgentStateObservationStream,
                                requireAgentDetailService = ::requireAgentDetailObservationService,
                            )
                            business.registerOAuthDomains(oauth, configurations) {
                                resolveMcpOAuthRedirectUri(resolvedBackendUrl.get())
                            }
                            business.registerEnvironmentTerminalDomains(terminalOperations, remoteFiles)
                            business.registerMcpToolDomains(
                                admission = admission,
                                store = configurations,
                                mcp = mcp,
                                remote = remote,
                                database = database,
                                repository = sessionStore,
                                environmentBridge = environmentBridge,
                                connectStore = environmentConnectStore,
                                remoteFiles = remoteFiles,
                                refreshMcpAuthorizing = refreshMcpAuthorizing,
                            )
                            business.registerCliToolDomains(
                                admission = admission,
                                database = database,
                                sessions = sessions,
                                repository = sessionStore,
                                providers = providers,
                                client = api,
                                environmentBridge = environmentBridge,
                                remoteFiles = remoteFiles,
                            )
                            business.registerCliPersonalDomains(
                                database = database,
                                admission = admission,
                                agentSql = persistence.agentSql,
                                waits = waits,
                                turnStore = turnStore,
                                sessions = sessions,
                                agents = repository,
                                providers = providers,
                                openAiClient = api,
                                environmentInventory = environmentConnectStore,
                                environmentBridge = environmentBridge,
                            )
                            // Legacy /api/cli is retired; invalid X-Kodex-Protocol hits the pre-routing 426 gate and same-version requests fall through to installCloudStaticWebRoutes (404, no body read).
                        }

                        route(AgentConnectWebSocketPath) {
                            install(NoStoreHeadersPlugin)
                            authenticate(AgentBearerAuth) {
                                webSocket {
                                    call.completeHttpRequest()
                                    val agentPrincipal = call.principal<AgentPrincipal>()!!
                                    activeHub.channel.runAgentWebSocketSession(
                                        session = KtorEnvironmentFrameSession(this),
                                        tokenContext = agentPrincipal.tokenContext,
                                        expectedProtocolVersion = protocolVersion,
                                        refreshStdioForHandshake = configurations::refreshStdioForHandshake,
                                    )
                                }
                                get {
                                    call.respond(HttpStatusCode.BadRequest, CloudErrorResponse("WebSocket upgrade required."))
                                }
                            }
                        }

                        installCloudAgentTerminalMetadataRoutes(terminalOperations)
                        installCloudAgentRetiredTerminalReportRoute()
                        installCloudAgentFileTransferRoutes(activeHub.channel.fileTransfers)

                        installCloudStaticWebRoutes(config, protocolVersion, webAssets = webAssets)
                    }
                }

                drainApi = {
                    // In all mode the mounted workspace still needs the live channel until turns finish.
                    if (!role.runsWorker) activeHub.channel.closeAdmission()
                    coroutineScope {
                        launch { businessSubscriptions.drain() }
                        smtpDelivery?.let { delivery -> launch { delivery.drain() } }
                    }
                }
                closeApi = {
                    closeBackendResources(null,
                        { engine.stopSuspend(gracePeriodMillis = 200, timeoutMillis = 2_000) },
                        { contextSourcesSnapshotStore.close() },
                        { detachEnvTokenListener() }, { oauthAttemptStore.close() }, { catalogScope.cancelAndJoin() },
                    )
                }
                contextSourcesSnapshotStore.start()
                frontendErrorHookDispatcher.start()
                backgroundScope.launch(Dispatchers.IO + CoroutineName("cloud-auth-reverify")) {
                    monitorCloudCredentialRevocations(
                        bus, namespace, config.authReverifyIntervalMs, activeHub.channel::reverifyActiveConnections,
                        { userId ->
                            runAuthReverifyConsumers(
                                { businessSubscriptions.reverifyUser(userId) },
                                { installedWorkspaceObservationRef.get()?.revocations?.onUserReverifyRequested(userId) },
                                { installedAgentStateObservationRef.get()?.revocations?.onReverifyUser?.invoke(userId) },
                                { agentDetailRevocationWakeHub.notifyUserAnyTenant(userId) },
                            )
                        },
                    ) { scope ->
                        runAuthReverifyConsumers(
                            { businessSubscriptions.reverifyActive(scope) },
                            { installedWorkspaceObservationRef.get()?.revocations?.onScopeReverifyRequested(scope) },
                            { installedAgentStateObservationRef.get()?.revocations?.onReverifySubscriptions?.invoke(scope) },
                            { agentDetailRevocationWakeHub.notifyAllSubscribers() },
                        )
                        serverLogger.debug { "business SSE capacity ${businessSubscriptions.snapshot()}" }
                    }
                }
                ensureAdmission()
                activateApiLiveObservationAndTurnRecovery()
                ensureAdmission()
                engine.startSuspend(wait = false)
                val boundPort = engine.engine.resolvedConnectors().single().port
                if (role == CloudBackendRole.All && resolvedBackendUrl.get().isEmpty()) {
                    val scheme = if (config.tls != null) "https" else "http"
                    resolvedBackendUrl.set(formatBoundBackendBaseUrl(scheme, config.host, boundPort))
                }
                val watchdog = if (role.runsWorker) startWorkers() else null
                CloudBackendHandle(boundPort, config.tls != null, activeHub.channel.backendInstanceId,
                    activeHub, watchdog, effectiveRegistry)
            },
            stop = { beginDrain() },
            block = block,
        )
    }

    private fun startCloudTurnWorkers(
        persistence: CloudStorage,
        tokenStore: PostgresAuthTokenStore,
        activeHub: EnvironmentConnectionHub,
        environmentTerminalStore: RedisEnvironmentTerminalStore,
        terminalEvents: PostgresTerminalEvents,
        wakeupSource: TurnWakeupSource,
        freshRuntimeOpener: CloudFreshTurnRuntimeOpener,
        onTurnSettled: suspend (AgentId, AgentTurnSettlement) -> Unit,
    ): TurnWatchdog {
        val workerScope = checkNotNull(consumers)
        val turnScope = CoroutineScope(
            owner.coroutineContext + checkNotNull(executions) + CoroutineName("cloud-turn-execution") +
                (CloudTelemetry.active()?.turnObserver ?: EmptyCoroutineContext),
        )
        synchronized(drainLock) { ensureWorkerAdmission() }
        persistence.startScheduleRunner()
        workerScope.launch(CoroutineName("cloud-auth-prune")) { tokenStore.runExpiryCleanup() }
        val outboxTurnStore: TurnStore = RecoveryGatedOutboxTurnStore(
            delegate = turnStore,
            recoveryGate = recoveryGate,
            ensureWorkerAdmission = ::ensureWorkerExecutionAdmission,
        )
        WakeupOutboxWorker(
            database = database,
            scope = workerScope,
            turnStore = outboxTurnStore,
            wakeups = persistence.hints.outboxWakeups,
            admissionWindowMs = minOf(30_000L, (turnStore.deduplicationTtlMs / 2L).coerceAtLeast(1L)),
            onDeadLetterAlert = { agentId, commandId, reason ->
                serverLogger.error { "Wakeup outbox dead-lettered for agent=${agentId.value} commandId=$commandId reason=$reason" }
            },
            onStorageHandoff = ::closeWorkerAdmission,
        )
        environmentTerminalStore.startLeaseReaper(
            scope = workerScope,
            events = terminalEvents,
            onStorageHandoff = ::closeWorkerAdmission,
        ) { env, ref ->
            activeHub.dispatchTerminalKill(env, ref)
        }
        val continuityCheck = CloudRunGenerationContinuityCheck {
            !draining && !workerAdmissionClosed && recoveryGate.isAdmissionOpen()
        }
        val candidateScanner = turnRecoveryPorts.candidateScanner
            ?: postgresTurnRecoveryCandidateScanner(database, database.ioDispatcher)
        val durableStateReader = turnRecoveryPorts.durableStateReader
            ?: postgresDurableTurnStateReader(database, database.ioDispatcher)
        val watchdogDurableStateReader = turnRecoveryPorts.watchdogDurableStateReader
            ?: postgresWatchdogDurableStateReader(database, database.ioDispatcher)
        val turnSealer = turnRecoveryPorts.turnSealer
            ?: postgresLostOwnerTurnSealer(database, database.ioDispatcher)
        val acpLostOwnerFailure: CloudAcpLostOwnerFailurePort = turnRecoveryPorts.acpLostOwnerFailure
            ?: unboundAcpLostOwnerFailurePort()
        val fallbackScannerTurnStore: TurnStore = RecoveryGatedFallbackScannerTurnStore(
            delegate = turnStore,
            ensureWatchdogAdmission = ::ensureWatchdogAdmission,
        )
        startUnclosedTurnFallbackScanner(
            scope = workerScope,
            dependencies = CloudTurnRecoveryDependencies(
                turnStore = fallbackScannerTurnStore,
                turnScope = turnScope,
                candidateScanner = candidateScanner,
                activeOwner = { agentId ->
                    ensureWatchdogAdmission()
                    database.activeAgentOwner(agentId)
                },
                durableStateReader = durableStateReader,
                continuityCheck = continuityCheck,
                freshRuntimeOpener = freshRuntimeOpener,
                checkAdmission = { ensureWatchdogAdmission() },
                onStorageHandoff = ::closeWorkerAdmission,
            ),
            isDraining = { draining || workerAdmissionClosed },
            onStorageHandoff = ::closeWorkerAdmission,
        )
        if (config.turnManagedRetention) {
            validateRedisKeyRootsContract(
                actual = config.redisKeyRoots(),
                requireEnvTerminal = true,
                expectedOrderRoots = config.expectedOrderRedisRoots,
            )
            check(turnStore.managedRetention) {
                "Managed turn retention requires a managed RedisTurnStoreHandle."
            }
            val managedRetentionStore: RedisTurnStoreHandle = RecoveryGatedManagedRetentionStore(
                delegate = turnStore,
                recoveryGate = recoveryGate,
                ensureWatchdogAdmission = ::ensureWatchdogAdmission,
            )
            startManagedRetentionScanner(
                scope = workerScope,
                database = database,
                turnStore = managedRetentionStore,
                onStorageHandoff = ::closeWorkerAdmission,
            )
        }
        val watchdogTurnStore: TurnStore = RecoveryGatedWatchdogTurnStore(
            delegate = turnStore,
            ensureWatchdogAdmission = ::ensureWatchdogAdmission,
        )
        val watchdogReconciliation = CloudWatchdogReconciliationDependencies(
            database = database,
            turnStore = watchdogTurnStore,
            durableStateReader = watchdogDurableStateReader,
            continuityCheck = continuityCheck,
            checkAdmission = { ensureWatchdogAdmission() },
            turnSealer = turnSealer,
            acpLostOwnerFailure = acpLostOwnerFailure,
            dispatcher = database.ioDispatcher,
            onTurnSettled = onTurnSettled,
        )
        val rawWatchdog = TurnWatchdog(
            turnStore = watchdogTurnStore,
            resolveOwner = { agentId ->
                ensureWatchdogAdmission()
                resolveCloudWatchdogOwner(database, agentId)
            },
            reconcileEntry = { entry ->
                ensureWatchdogAdmission()
                reconcileClaimedWatchdogEntry(entry, watchdogReconciliation)
            },
            isRunGenerationContinuous = continuityCheck::isContinuous,
            checkAdmission = { ensureWatchdogAdmission() },
            onCleanAcpCall = { agentId, leaseId ->
                ensureWatchdogAdmission()
                activeHub.acp.reconcileWatchdogSettled(agentId, leaseId.value)
            },
            onStorageHandoff = ::closeWorkerAdmission,
        )
        val watchdog: TurnWatchdog = RecoveryGatedTurnWatchdog(
            delegate = rawWatchdog,
            recoveryGate = recoveryGate,
            isDraining = { draining || workerAdmissionClosed },
            ensureWatchdogAdmission = ::ensureWatchdogAdmission,
        )
        val workerTurnStore: TurnStore = RecoveryGatedWorkerTurnStore(
            delegate = turnStore,
            ensureWorkerAdmission = ::ensureWorkerExecutionAdmission,
        )
        val worker = TurnWakeupWorker(
            source = wakeupSource,
            prefetch = config.turnWakeupPrefetch,
            activeOwner = { agentId ->
                ensureWorkerExecutionAdmission()
                database.activeAgentOwner(agentId)
            },
            onStorageHandoff = ::closeWorkerAdmission,
        ) { agentId ->
            ensureWorkerExecutionAdmission()
            handleCloudTurnWakeup(
                agentId = agentId,
                turnStore = workerTurnStore,
                sessionRepository = persistence.sessions,
                turnScope = turnScope,
                durableStateReader = durableStateReader,
                continuityCheck = continuityCheck,
                freshRuntimeOpener = freshRuntimeOpener,
                checkAdmission = { ensureWorkerExecutionAdmission() },
                onStorageHandoff = ::closeWorkerAdmission,
            )
        }
        workerScope.launch(CoroutineName("cloud-turn-wakeup-worker")) {
            worker.run()
            if (!draining && !workerAdmissionClosed) error("Turn wakeup consumer exited unexpectedly.")
        }
        workerScope.launch(CoroutineName("cloud-turn-watchdog")) {
            watchdog.runLoop(config.turnWatchdogIntervalMs)
            if (!draining && !workerAdmissionClosed) error("Turn watchdog exited unexpectedly.")
        }
        return watchdog
    }
}

/**
 * Per-round §3.5 recovery gate wrapper around [TurnWakeupSource]: waits reactively for `Ready`
 * before consuming, pauses and joins the underlying consumer whenever the gate leaves `Ready`,
 * and fails closed (`false`, no `XACK`) on any dispatch raced with gate closure.
 */
private class RecoveryGatedTurnWakeupSource(
    private val delegate: TurnWakeupSource,
    private val recoveryGate: CloudTurnRecoveryGate,
    private val ensureWorkerAdmission: () -> Unit,
) : TurnWakeupSource {
    override val isReady: Boolean
        get() = recoveryGate.isAdmissionOpen() && delegate.isReady

    override suspend fun consume(
        prefetch: Int,
        onWakeup: suspend (agentIdValue: String) -> Boolean,
    ) {
        while (currentCoroutineContext().isActive) {
            recoveryGate.state.first { it is CloudTurnRecoveryGateState.Ready }
            val closedWhileRunning = AtomicBoolean(false)
            val delegateReturned = AtomicBoolean(false)
            coroutineScope {
                val consumerJob = launch(start = CoroutineStart.LAZY) {
                    delegate.consume(prefetch = prefetch) { agentIdValue ->
                        try {
                            ensureWorkerAdmission()
                        } catch (_: CloudTurnRecoveryBlockedException) {
                            return@consume false
                        }
                        onWakeup(agentIdValue)
                    }
                    delegateReturned.set(true)
                }
                val watcherJob = launch(start = CoroutineStart.UNDISPATCHED) {
                    recoveryGate.state.first { it !is CloudTurnRecoveryGateState.Ready }
                    closedWhileRunning.set(true)
                    consumerJob.cancel(CancellationException("Cloud turn recovery gate closed."))
                }
                if (!closedWhileRunning.get()) {
                    consumerJob.start()
                }
                try {
                    consumerJob.join()
                } finally {
                    watcherJob.cancel()
                }
            }
            if (delegateReturned.get()) {
                return
            }
        }
    }
}

/**
 * Per-round §3.5 recovery gate wrapper around [TurnWatchdog]: enforces [CloudTurnRecoveryGate] on
 * every `runLoop` iteration and every direct `reconcileExpired` call rather than only at startup.
 */
private class RecoveryGatedTurnWatchdog(
    private val delegate: TurnWatchdog,
    private val recoveryGate: CloudTurnRecoveryGate,
    private val isDraining: () -> Boolean,
    private val ensureWatchdogAdmission: () -> Unit,
) : TurnWatchdog {
    override suspend fun reconcileExpired(limit: Int): Int {
        require(limit > 0) { "limit must be positive, got $limit." }
        ensureWatchdogAdmission()
        return delegate.reconcileExpired(limit)
    }

    override suspend fun runLoop(intervalMs: Long) {
        require(intervalMs > 0L) { "intervalMs must be positive, got $intervalMs." }
        while (currentCoroutineContext().isActive) {
            delay(intervalMs)
            if (isDraining() || !recoveryGate.isAdmissionOpen()) continue
            try {
                reconcileExpired()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (blocked: CloudTurnRecoveryBlockedException) {
                serverLogger.debug { "Turn watchdog sweep deferred while recovery gate is closed: ${blocked.reason}" }
            } catch (stopping: BackendStopping) {
                if (isDraining()) return
                serverLogger.debug { "Turn watchdog sweep deferred while backend admission is stopping." }
            } catch (failure: Throwable) {
                serverLogger.warn(failure.forDiagnosticLog()) { "Watchdog reconcileExpired sweep failed" }
            }
        }
    }
}

/** Enforces Watchdog §3.5 gate admission immediately before every Watchdog Redis claim/mutation. */
private class RecoveryGatedWatchdogTurnStore(
    private val delegate: TurnStore,
    private val ensureWatchdogAdmission: () -> Unit,
) : TurnStore by delegate {
    override suspend fun inspectTurnRecoveryState(agentId: AgentId): TurnRecoveryStatus {
        ensureWatchdogAdmission()
        return delegate.inspectTurnRecoveryState(agentId)
    }

    override suspend fun claimExpiredWatchdog(limit: Int): List<WatchdogEntry> {
        ensureWatchdogAdmission()
        return delegate.claimExpiredWatchdog(limit)
    }

    override suspend fun wakeWatchdogWorkIfClaimed(
        entry: WatchdogEntry,
        recovery: TurnControl.Resume?,
        wakeEvenIfIdle: Boolean,
    ): Boolean {
        ensureWatchdogAdmission()
        return delegate.wakeWatchdogWorkIfClaimed(entry, recovery, wakeEvenIfIdle)
    }

    override suspend fun removeWatchdogIfClaimed(entry: WatchdogEntry): Boolean {
        ensureWatchdogAdmission()
        return delegate.removeWatchdogIfClaimed(entry)
    }

    override suspend fun discardWatchdogWorkIfClaimed(entry: WatchdogEntry): Boolean {
        ensureWatchdogAdmission()
        return delegate.discardWatchdogWorkIfClaimed(entry)
    }
}

/** Enforces Worker §3.5 gate admission on wakeup-handler Redis clearing/inspection without gating lease renewal. */
private class RecoveryGatedWorkerTurnStore(
    private val delegate: TurnStore,
    private val ensureWorkerAdmission: () -> Unit,
) : TurnStore by delegate {
    override suspend fun clearWakeup(agentId: AgentId) {
        ensureWorkerAdmission()
        delegate.clearWakeup(agentId)
    }

    override suspend fun inspectTurnRecoveryState(agentId: AgentId): TurnRecoveryStatus {
        ensureWorkerAdmission()
        return delegate.inspectTurnRecoveryState(agentId)
    }

    override suspend fun listRawControlsWithVersion(agentId: AgentId): RawControlsSnapshot {
        ensureWorkerAdmission()
        return delegate.listRawControlsWithVersion(agentId)
    }
}

/**
 * Enforces Worker §3.5 gate admission on [WakeupOutboxWorker]: waits reactively on `currentTimeMs`
 * before claiming `pg_wakeup_outbox` rows and fails closed on `enqueueControl` if the gate closes mid-batch.
 */
private class RecoveryGatedOutboxTurnStore(
    private val delegate: TurnStore,
    private val recoveryGate: CloudTurnRecoveryGate,
    private val ensureWorkerAdmission: () -> Unit,
) : TurnStore by delegate {
    override suspend fun currentTimeMs(): Long {
        recoveryGate.state.first { it is CloudTurnRecoveryGateState.Ready }
        ensureWorkerAdmission()
        return delegate.currentTimeMs()
    }

    override suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
        notAfterMs: Long?,
    ): ControlAdmission {
        ensureWorkerAdmission()
        return delegate.enqueueControl(agentId, control, deduplicationScope, notAfterMs)
    }
}

/** Enforces Watchdog §3.5 gate admission inside periodic unclosed-turn fallback sweeps before handoff. */
private class RecoveryGatedFallbackScannerTurnStore(
    private val delegate: TurnStore,
    private val ensureWatchdogAdmission: () -> Unit,
) : TurnStore by delegate {
    override suspend fun inspectTurnRecoveryState(agentId: AgentId): TurnRecoveryStatus {
        ensureWatchdogAdmission()
        return delegate.inspectTurnRecoveryState(agentId)
    }

    override suspend fun listRawControlsWithVersion(agentId: AgentId): RawControlsSnapshot {
        ensureWatchdogAdmission()
        return delegate.listRawControlsWithVersion(agentId)
    }
}

/**
 * Enforces Watchdog §3.5 gate admission on managed-retention scans: waits reactively before `SCAN`
 * and fails closed on candidate inspection, queue slicing, wake, and watermark retirement.
 */
private class RecoveryGatedManagedRetentionStore(
    private val delegate: RedisTurnStoreHandle,
    private val recoveryGate: CloudTurnRecoveryGate,
    private val ensureWatchdogAdmission: () -> Unit,
) : RedisTurnStoreHandle by delegate {
    override val managedRetention: Boolean
        get() = delegate.managedRetention

    override suspend fun scanManagedRetentionCandidates(
        cursor: String,
        countHint: Int,
    ): ManagedRetentionCandidatePage {
        recoveryGate.state.first { it is CloudTurnRecoveryGateState.Ready }
        ensureWatchdogAdmission()
        return delegate.scanManagedRetentionCandidates(cursor, countHint)
    }

    override suspend fun inspectManagedRetentionCandidate(agentId: AgentId): ManagedRetentionRedisSnapshot {
        ensureWatchdogAdmission()
        return delegate.inspectManagedRetentionCandidate(agentId)
    }

    override suspend fun sliceManagedRetentionControls(
        agentId: AgentId,
        offset: Long,
        limit: Int,
        expectedVersion: String?,
    ): ManagedRetentionControlsSlice {
        ensureWatchdogAdmission()
        return delegate.sliceManagedRetentionControls(agentId, offset, limit, expectedVersion)
    }

    override suspend fun wakeOrphanedControlsIfUnchanged(
        agentId: AgentId,
        expectedVersion: String,
    ): ManagedRetentionWakeResult {
        ensureWatchdogAdmission()
        return delegate.wakeOrphanedControlsIfUnchanged(agentId, expectedVersion)
    }

    override suspend fun retireDeletedWatermarksIfUnchanged(
        agentId: AgentId,
        expectedControlsVersion: String?,
        expectedHead: String?,
    ): ManagedRetentionRetireResult {
        ensureWatchdogAdmission()
        return delegate.retireDeletedWatermarksIfUnchanged(agentId, expectedControlsVersion, expectedHead)
    }
}

/**
 * Enforces API control §3.5 gate admission on mutating control entry points while leaving already-acquired
 * parked-stop lease cleanup (`ackControl`, `releaseAndWake`) and lease renewal unaffected.
 */
private class RecoveryGatedApiControlTurnStore(
    private val delegate: TurnStore,
    private val ensureApiControlAdmission: () -> Unit,
) : TurnStore by delegate {
    override suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
        notAfterMs: Long?,
    ): ControlAdmission {
        ensureApiControlAdmission()
        return delegate.enqueueControl(agentId, control, deduplicationScope, notAfterMs)
    }

    override suspend fun signalCancel(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId?,
        reason: TurnStopReason,
    ): StopResult {
        ensureApiControlAdmission()
        return delegate.signalCancel(agentId, expectedLeaseId, reason)
    }

    override suspend fun acquireParkedStopLease(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        expectedControlsVersion: Long?,
        verifyBeforeStart: suspend () -> Unit,
    ): TurnLease? {
        ensureApiControlAdmission()
        return delegate.acquireParkedStopLease(
            agentId = agentId,
            leaseId = leaseId,
            expectedControlsVersion = expectedControlsVersion,
            verifyBeforeStart = {
                ensureApiControlAdmission()
                verifyBeforeStart()
                ensureApiControlAdmission()
            },
        )
    }
}

private class CloudPreparedSessionTitleTarget(
    val target: SessionTitleTarget,
) : PreparedSessionTitleTarget(
    config = target.config,
    catalogIdentity = target.catalogIdentity,
    rowSource = target.rowSource,
)

/**
 * Recovery-only [AgentRuntime] wrapper that forbids ordinary [drainControls] execution and
 * exposes only cancelling-takeover-only handoff settlement under the recovery lifecycle fence.
 */
private class RecoveryCancellingOnlyAgentRuntime(
    private val delegate: AgentRuntime,
    private val ensureBeforeSettle: suspend () -> Unit,
) : AgentRuntime {
    override suspend fun drainControls(onLeaseAcquired: () -> Unit) {
        throw UnsupportedOperationException(
            "Recovery cancelling runtime cannot be used for ordinary drainControls().",
        )
    }

    override suspend fun settleRetainedCancellingHandoff(
        expectedRetainedLeaseId: TurnLeaseId,
        expectedTurnClock: TurnClock,
        takeover: RetainedCancellingTurnTakeover,
    ): RetainedCancellingHandoffResult {
        ensureBeforeSettle()
        return delegate.settleRetainedCancellingHandoff(
            expectedRetainedLeaseId = expectedRetainedLeaseId,
            expectedTurnClock = expectedTurnClock,
            takeover = takeover,
        )
    }
}

private inline fun submitNotification(channel: String, fact: TurnFact, submit: () -> Unit) {
    try {
        submit()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: StorageHandoff) {
        // Primary storage version fence: skip logging or retrying notification submission.
    } catch (failure: Exception) {
        serverLogger.warn(failure.forDiagnosticLog()) { "Could not enqueue $channel notification for agent=${fact.agentId}." }
    }
}
private sealed interface CloudAgentDetailRevocationSignal {
    data object All : CloudAgentDetailRevocationSignal
    data class Tenant(val tenantId: TenantId) : CloudAgentDetailRevocationSignal
    data class User(val tenantId: TenantId?, val userId: UserId) : CloudAgentDetailRevocationSignal
}

/** Process-local wake hub bridging auth/membership/tenant revocations into active A52 streams (§4.4). */
private class CloudAgentDetailRevocationWakeHub : AgentDetailRevocationWakeSource {
    private val signals = MutableSharedFlow<CloudAgentDetailRevocationSignal>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    fun notifyAllSubscribers() {
        signals.tryEmit(CloudAgentDetailRevocationSignal.All)
    }

    fun notifyTenant(tenantId: TenantId) {
        signals.tryEmit(CloudAgentDetailRevocationSignal.Tenant(tenantId))
    }

    fun notifyUser(tenantId: TenantId, userId: UserId) {
        signals.tryEmit(CloudAgentDetailRevocationSignal.User(tenantId = tenantId, userId = userId))
    }

    fun notifyUserAnyTenant(userId: UserId) {
        signals.tryEmit(CloudAgentDetailRevocationSignal.User(tenantId = null, userId = userId))
    }

    fun notifyOwner(owner: ProjectionOwner) {
        signals.tryEmit(CloudAgentDetailRevocationSignal.User(tenantId = owner.tenantId, userId = owner.ownerUserId))
    }

    override fun subscribeRevocations(caller: UserContext): Flow<Unit> =
        signals
            .filter { signal ->
                when (signal) {
                    CloudAgentDetailRevocationSignal.All -> true
                    is CloudAgentDetailRevocationSignal.Tenant -> signal.tenantId == caller.tenantId
                    is CloudAgentDetailRevocationSignal.User ->
                        signal.userId == caller.userId && (signal.tenantId == null || signal.tenantId == caller.tenantId)
                }
            }
            .map {}
}
