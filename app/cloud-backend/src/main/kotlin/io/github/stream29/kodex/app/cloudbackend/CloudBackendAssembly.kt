@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpBridgeQueries
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.HubAcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.HubAcpEnvironmentUsagePort
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentruntime.composition.buildMasterAgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.composition.ownerBoundAgentRuntimeFactory
import io.github.stream29.kodex.agentruntime.contract.TurnStreamSink
import io.github.stream29.kodex.agentsession.*
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.PreparedSessionTitleTarget
import io.github.stream29.kodex.agentsession.contract.SessionTitleGenerationResult
import io.github.stream29.kodex.agentsession.contract.SessionTitleGenerator
import io.github.stream29.kodex.agentsession.contract.sanitizeGeneratedSessionTitle
import io.github.stream29.kodex.agentsession.contract.truncateSessionTitleInput
import io.github.stream29.kodex.agentsession.notification.TurnNotificationSource
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.AgentTurnSettlement
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresErrorKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.agentturn.core.TurnWakeupSource
import io.github.stream29.kodex.agentturn.core.TurnWakeupWorker
import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.app.backend.persistence.AdmissionPresealController
import io.github.stream29.kodex.app.backend.persistence.CloudAgentCliHostLiveness
import io.github.stream29.kodex.app.backend.persistence.PresealInFlightKind
import io.github.stream29.kodex.app.backend.persistence.CloudCommandAdmission
import io.github.stream29.kodex.app.backend.persistence.CloudEnvironmentAuth
import io.github.stream29.kodex.app.backend.persistence.CloudCommitHints
import io.github.stream29.kodex.app.backend.persistence.bindCloudCommitHints
import io.github.stream29.kodex.app.backend.persistence.CloudStorage
import io.github.stream29.kodex.app.backend.persistence.PostgresAcpClientConfigStore
import io.github.stream29.kodex.agentstorage.postgres.activeAgentOwner
import io.github.stream29.kodex.agentstorage.postgres.reviewAgentTarget
import io.github.stream29.kodex.app.backend.persistence.PostgresUserTenantStore
import io.github.stream29.kodex.app.backend.persistence.PostgresMcpServerStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUserNotificationHookStore
import io.github.stream29.kodex.app.backend.persistence.cloudTenantInvitations
import io.github.stream29.kodex.app.backend.persistence.CloudMembershipRuntime
import io.github.stream29.kodex.auth.TenantMembershipService
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.app.backend.persistence.PostgresAdminStore
import io.github.stream29.kodex.app.backend.persistence.PostgresAuthTokenStore
import io.github.stream29.kodex.app.backend.persistence.broadcastTenantDeletionInvalidation
import io.github.stream29.kodex.app.backend.persistence.publishClusterInstanceHeartbeat
import io.github.stream29.kodex.app.backend.persistence.PostgresDeviceAuthStore
import io.github.stream29.kodex.app.backend.persistence.PostgresEmailAccountStore
import io.github.stream29.kodex.app.backend.persistence.PostgresEnvironmentShellStore
import io.github.stream29.kodex.app.backend.persistence.PostgresEnvironmentStore
import io.github.stream29.kodex.app.backend.persistence.PostgresMcpAuthorizingObserver
import io.github.stream29.kodex.app.backend.persistence.PostgresOAuthAttemptStore
import io.github.stream29.kodex.app.backend.persistence.PostgresPasskeyStore
import io.github.stream29.kodex.app.backend.persistence.PostgresProviderStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSettingsStore
import io.github.stream29.kodex.app.backend.persistence.PostgresWebPushSubscriptionStore
import io.github.stream29.kodex.app.backend.persistence.RedisAgentCliCredentialStore
import io.github.stream29.kodex.app.backend.persistence.RedisEnvironmentTerminalStore
import io.github.stream29.kodex.app.backend.persistence.authRevocationPublisher
import io.github.stream29.kodex.app.backend.persistence.formatBoundBackendBaseUrl
import io.github.stream29.kodex.app.backend.persistence.CloudTurnLauncher
import io.github.stream29.kodex.app.backend.persistence.handleCloudTurnWakeup
import io.github.stream29.kodex.app.backend.persistence.monitorCloudCredentialRevocations
import io.github.stream29.kodex.app.backend.persistence.openCloudStorage
import io.github.stream29.kodex.app.backend.persistence.resolveMcpOAuthRedirectUri
import io.github.stream29.kodex.app.backend.persistence.inspectClaimedPostgresAgentSnapshot
import io.github.stream29.kodex.auth.AgentPrincipal
import io.github.stream29.kodex.auth.AuthService
import io.github.stream29.kodex.auth.AuthenticatedAgentCaller
import io.github.stream29.kodex.auth.EmailVerificationMode
import io.github.stream29.kodex.auth.EmailVerificationPolicy
import io.github.stream29.kodex.auth.EmailVerificationService
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.app.backend.persistence.PostgresEventWaits
import io.github.stream29.kodex.app.backend.persistence.PostgresTerminalEvents
import io.github.stream29.kodex.app.backend.persistence.terminalAuthFloor
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentMaxFrameBytes
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.ExternalPresealGate
import io.github.stream29.kodex.environment.host.NoOpPresealGate
import io.github.stream29.kodex.environment.host.OnEnvironmentRevoked
import io.github.stream29.kodex.environment.host.abortReservedHandshakeLocksAndAwaitGrace
import io.github.stream29.kodex.environment.host.runAgentWebSocketSession
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.eventing.router.TurnFact
import io.github.stream29.kodex.mcp.cloud.RemoteMcpService
import io.github.stream29.kodex.mcp.cloud.remoteMcpService
import io.github.stream29.kodex.mcp.backend.McpBackgroundAdmission
import io.github.stream29.kodex.mcp.backend.McpLogin
import io.github.stream29.kodex.mcp.backend.McpBackendManager
import io.github.stream29.kodex.mcp.backend.createMcpManager
import io.github.stream29.kodex.mcp.backend.createMcpOAuthClient
import io.github.stream29.kodex.openai.client.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as ModelClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as LoginClient
import io.github.stream29.kodex.provider.OpenAiSessionTitleGenerator
import io.github.stream29.kodex.provider.OpenAiTitleResult
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.provider.ProviderOAuth
import io.github.stream29.kodex.provider.SessionTitleExecutionTarget
import io.github.stream29.kodex.provider.SessionTitleTarget
import io.github.stream29.kodex.provider.TitleStructuredOutput
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogSnapshot
import io.github.stream29.kodex.provider.llm.createLlmProvider
import io.github.stream29.kodex.provider.llm.createStructuredOutput
import io.github.stream29.kodex.provider.llm.acp.probeAcpConfigOptions
import io.github.stream29.kodex.provider.llm.listModels
import io.github.stream29.kodex.terminal.ScriptRunService
import io.github.stream29.kodex.terminal.TerminalShellPort
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.app.backend.persistence.RedisIpAttemptLimiter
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
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
    private val drainSignal = MutableStateFlow(false)
    private val workerDrainSignal = MutableStateFlow(false)
    private var detachStorageHandoff: AutoCloseable? = null
    @Volatile private var workersStarted = false
    private var memberRemovalRecoveryJob: Job? = null
    private var wakeupOutboxWorker: WakeupOutboxWorker? = null
    private var authPruneJob: Job? = null
    private var terminalReaperJob: Job? = null
    private var unclosedScannerJob: Job? = null
    private var managedRetentionJob: Job? = null
    private var wakeupWorkerJob: Job? = null
    private var watchdogJob: Job? = null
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
    private var commitHints: CloudCommitHints? = null
    private var storage: CloudStorage? = null
    private var cliAssetService: CloudCliAssetService? = null
    private var smtpDelivery: SmtpDelivery? = null
    private val subscriptionsRef = AtomicReference<CloudBusinessSubscriptions?>(null)
    private val activeHubRef = AtomicReference<EnvironmentConnectionHub?>(null)
    internal val preseal: AdmissionPresealController = AdmissionPresealController(
        role = role.wireValue,
        appVersion = protocolVersion,
        markerFilePath = if (role.runsApi) config.presealFilePath else null,
        stateFilePath = if (role.runsApi) config.presealStateFilePath else null,
        statusFilePath = if (role.runsApi) config.presealStatusFilePath else null,
        expectedImageDigest = if (role.runsApi) config.presealImageDigest else null,
        bootstrapAnchorFilePath = if (role.runsApi) config.presealBootstrapFilePath else null,
        liveEnvironmentSessionsProvider = { activeHubRef.get()?.channel?.liveSessionCount() },
        pendingEnvironmentCallsProvider = { activeHubRef.get()?.channel?.pendingCallCount() },
        detachingEnvironmentSessionsProvider = { activeHubRef.get()?.channel?.detachingSessionCount() },
    )

    private val rootTurnLauncher = CloudTurnLauncher { turnScope, context, block ->
        synchronized(drainLock) {
            ensureWorkerAdmission()
            turnScope.async(context = context, start = CoroutineStart.LAZY, block = block)
        }.also { deferred ->
            deferred.start()
        }
    }

    /**
     * Idempotent, zero-I/O worker admission gate split out from [beginDrain].
     * Closes new worker claims, schedules, OAuth refresh sweeps, and consumer loops without
     * shutting down the API in `All` mode or cancelling unrelated in-flight turns.
     */
    fun closeWorkerAdmission() {
        val (shouldClose, currentStorage, currentProviders) = synchronized(drainLock) {
            if (workerAdmissionClosed) {
                Triple(false, null, null)
            } else {
                workerAdmissionClosed = true
                Triple(true, storage, providerManager)
            }
        }
        if (!shouldClose) return
        workerDrainSignal.value = true
        currentStorage?.beginScheduleDrain()
        currentProviders?.beginOAuthRefreshDrain()
        consumers?.cancel()
    }

    fun beginDrain() {
        val shouldDrain = synchronized(drainLock) {
            if (draining) {
                false
            } else {
                draining = true
                true
            }
        }
        if (shouldDrain) {
            drainSignal.value = true
        }
        closeWorkerAdmission()
    }

    private fun ensureAdmission() {
        if (draining) throw BackendStopping()
        checkAdmission()
    }

    private fun ensureWorkerAdmission() {
        if (draining || workerAdmissionClosed) throw BackendStopping()
        checkAdmission()
    }

    private fun areCriticalConsumersAlive(): Boolean {
        if (!workersStarted) return false
        if (consumers?.isActive != true) return false
        if (wakeupWorkerJob?.isActive != true) return false
        if (watchdogJob?.isActive != true) return false
        if (wakeupOutboxWorker?.isRunning != true) return false
        if (terminalReaperJob?.isActive != true) return false
        if (unclosedScannerJob?.isActive != true) return false
        if (authPruneJob?.isActive != true) return false
        if (config.turnManagedRetention && managedRetentionJob?.isActive != true) return false
        return true
    }

    private suspend fun drainBeforeShutdown() {
        val drainTimeoutMs = config.turnDrainTimeoutMs
        val finished = withTimeoutOrNull(drainTimeoutMs) {
            coroutineScope {
                launch { drainApi() }
                if (role.runsWorker) {
                    launch { storage?.awaitScheduleDrain() }
                    launch { providerManager?.awaitOAuthRefreshDrain() }
                    launch { memberRemovalRecoveryJob?.join() }
                    launch {
                        val turns = checkNotNull(executions)
                        // Only consumers create root turns. Keep existing turns and their renewal jobs alive.
                        checkNotNull(consumers).coroutineContext.job.join()
                        turns.complete()
                        turns.join()
                    }
                }
            }
        }
        if (finished == null) {
            if (role.runsApi && preseal.isSealed && !preseal.snapshot().businessAdmissionDrained) {
                preseal.recordJoinTimeout()
            }
            serverLogger.warn {
                "Graceful drain timed out after ${drainTimeoutMs}ms; cancelling remaining background tasks and turns for recovery."
            }
        }
    }

    override suspend fun close() = close(null)

    suspend fun close(failure: Throwable?) {
        beginDrain()
        closeBackendResources(failure,
            { detachStorageHandoff?.close() },
            { drainBeforeShutdown() },
            { preseal.close() },
            { executions?.cancel() }, { executions?.join() },
            { storage?.shutdownSessions() },
            { providerManager?.cancelOAuthRefreshLoop() },
            { memberRemovalRecoveryJob?.cancel() }, { memberRemovalRecoveryJob?.join() },
            { backgroundScope.cancelAndJoin() },
            { bridges?.close() }, { notificationSource.onFact = null }, { notifications?.closeAndJoin() },
            { webPush?.closeAndJoin() },
            { frontendHooks?.closeAndJoin() }, { manager?.close() }, { remoteService?.close() }, closeHub, closeApi,
            { smtpDelivery?.close() }, { probe?.close() }, { terminalStore?.close() }, { cliAssetService?.close() },
            { storage?.closeAndDrain() }, { persistenceScope.cancelAndJoin() }, { notificationSource.close() },
            { providerManager?.close() }, { commitHints?.closeAndJoin() }, { owner.cancelAndJoin() }, { client?.close() }, { loginClient?.close() },
        )
    }

    suspend fun <R> assemble(block: suspend CoroutineScope.(CloudBackendHandle) -> R): R {
        ensureAdmission()
        if (role.runsApi) {
            // Synchronously evaluate persistent H3 pre-seal marker before any admission or bind so
            // pod restarts while sealed never re-admit business requests.
            preseal.evaluateInitialMarker()
        }
        if (role.runsWorker) {
            detachStorageHandoff = database.registerStorageHandoffListener(::closeWorkerAdmission)
        }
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
        ).also {
            val alreadyDraining = synchronized(drainLock) {
                providerManager = it
                draining || workerAdmissionClosed
            }
            if (alreadyDraining) it.beginOAuthRefreshDrain()
            it.start()
        }
        val shellStore = PostgresEnvironmentShellStore(database, Clock.System)
        val shellCatalog = shellStore.catalog(shellProbe(environmentBridge::currentHub))
        val resolvedBackendUrl = AtomicReference(config.publicBaseUrl?.trim()?.takeIf(String::isNotEmpty)
            ?.let { parseNormalizedBackendEndpoint(it).httpBaseUrl }.orEmpty())
        val effectiveRegistry = AgentCliCredentialRegistry(
            RedisAgentCliCredentialStore(sharedRedis, namespace, database), java.util.UUID.randomUUID().toString(),
        )
        val environmentAuth = CloudEnvironmentAuth(sharedRedis, tokenStore, namespace)
        val previousBridgeDatabase = environmentBridge.currentDatabase()
        val presealGate: ExternalPresealGate = if (role.runsApi) {
            object : ExternalPresealGate {
                override val isSealed: Boolean get() = preseal.isSealed
                override fun <T> withGateLock(block: (sealed: Boolean) -> T): T = preseal.withAdmissionGate(block)
                override fun <T> withCommitWindowLock(block: (sealed: Boolean) -> T): T = preseal.withSealedStateLock(block)
                override fun tryEnterCommitWindow(): Boolean = preseal.tryEnterCommitWindow()
                override fun exitCommitWindow() = preseal.exitCommitWindow()
            }
        } else {
            NoOpPresealGate
        }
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
            presealGate = presealGate,
            onEnvironmentStateChanged = if (role.runsApi) preseal::notifyEnvironmentStateChanged else ({}),
            onEnvironmentUnsettled = if (role.runsApi) preseal::recordUnknownEnvironmentEffect else ({ _ -> }),
        )
        closeHub = {
            activeHubRef.set(null)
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
        activeHubRef.set(activeHub)
        if (role.runsApi) {
            preseal.registerOnSealed { activeHub.channel.presealAdmission() }
            preseal.registerOnReopened { activeHub.channel.reopenPresealAdmission() }
            preseal.registerHasUnconfirmedFencesCheck { activeHub.channel.hasUnconfirmedHandshakeFences() }
            preseal.registerOnCommitWindowDrainTimeout {
                runBlocking {
                    activeHub.channel.abortReservedHandshakeLocksAndAwaitGrace()
                }
            }
        }
        activeHub.acp.bind(config.turnKeyPrefix)
        val environmentConnectStore = activeHub.channel.inventory
        val environmentTerminalStore = RedisEnvironmentTerminalStore(
            redis = sharedRedis, bus = bus, namespace = "${config.turnKeyPrefix.trimEnd(':')}:env-terminal:v30",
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
        val runtimeFactory = execution?.let { llm ->
            val writer = checkNotNull(turnStreaming)
            val executionHooks = CloudExecutionReconfigureHooks(database::terminalAuthFloor, environmentBridge, acpBridges)
            ownerBoundAgentRuntimeFactory(database::activeAgentOwner) { user, storage, isSubagent, loadAgentPath, readAgentState, verifyBeforeStart ->
                ensureWorkerAdmission()
                val contextSources = unified.read(user).contextSources()
                buildMasterAgentRuntime(
                    storage = storage,
                    dependencies = KodexAgentDependencies(
                        llm = llm,
                        contextSources = contextSources.settings,
                        customContextRoots = contextSources.customRoots,
                        clock = clock,
                        turnStore = turnStore,
                        loadAgentPath = loadAgentPath,
                        readAgentState = readAgentState,
                        availableShellsProvider = { readAvailableShellNames(shellCatalog, it) },
                        toolSetFactory = { agentStorage, deps, invocation ->
                            environmentBridge.createRemoteToolSet(agentStorage, invocation, deps.clock)
                        },
                        cwdEnvironmentName = environmentBridge::cwdEnvironmentName,
                        workspaceMount = environmentBridge::currentMount,
                    ),
                    recoverInterruptedTurns = true,
                    turnStreamSink = writer,
                    turnNotificationCallbacks = notificationSource,
                    executionReconfigureHooks = executionHooks,
                    isSubagent = isSubagent,
                    wakeupConditionalStart = config.turnManagedRetention,
                    verifyBeforeStart = {
                        ensureWorkerAdmission()
                        verifyBeforeStart()
                        ensureWorkerAdmission()
                    },
                )
            }
        }
        val persistence = openCloudStorage(
            persistenceScope, database, turnStore, clock, runtimeFactory,
            checkAdmission = ::ensureAdmission,
            redis = sharedRedis,
            environments = { environmentConnectStore.snapshot(currentUser()) },
            environmentChanges = environmentBridge.getEnvironmentsFlow(),
            acpClientConfigService = acpClientConfigService, acpUsage = acpUsage, acpBridges = acpBridges,
            sharedHints = hints,
            onStorageHandoff = { if (role.runsWorker) closeWorkerAdmission() },
        ).also {
            val alreadyDraining = synchronized(drainLock) {
                storage = it
                draining || workerAdmissionClosed
            }
            if (alreadyDraining) it.beginScheduleDrain()
        }
        sessionStore = persistence.sessions
        val removal = CloudMembershipRuntime(database, turnStore, effectiveRegistry, acpBridges, persistence::refreshAfterMemberRemoval,
            activeHub.channel::reverifyActiveConnections)
        val users = PostgresUserTenantStore(database, removal, onRevoked)
        val adminStore = PostgresAdminStore(database, clock)
        val membership = TenantMembershipService(users, removal)
        if (role.runsWorker) synchronized(drainLock) {
            if (!draining && !workerAdmissionClosed) {
                memberRemovalRecoveryJob = backgroundScope.launch(CoroutineName("cloud-member-removal-recovery")) {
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
                        hints.memberRemovalWakeups.collect { wakeups.trySend(Unit) }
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
            preseal = if (role.runsApi) preseal else null,
            executeHook = activeHub::executeBackendHook,
        ).also {
            notifications = it
            if (role.runsApi) {
                preseal.registerOnSealed { it.preseal() }
                preseal.registerOnReopened { it.reopenPreseal() }
            }
            it.start()
        }
        val pushStore = PostgresWebPushSubscriptionStore(database)
        val pushService = webPushConfig?.let { pushConfig ->
            CloudWebPushService(
                config = pushConfig,
                store = pushStore,
                ownerOf = database::activeAgentOwner,
                sessions = repository,
                preseal = if (role.runsApi) preseal else null,
            ).also {
                webPush = it
                if (role.runsApi) {
                    preseal.registerOnSealed { it.preseal() }
                    preseal.registerOnReopened { it.reopenPreseal() }
                }
                it.start()
            }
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
        val unavailable = { isDraining() || fatal.get() != null || runCatching { persistence.ensureAdmission() }.isFailure }
        val isWorkerReadyNow: () -> Boolean = {
            !unavailable() &&
                !workerAdmissionClosed &&
                turnWakeupSource?.isReady == true &&
                persistence.isSchedulerReady &&
                areCriticalConsumersAlive()
        }
        val workerReady: (suspend () -> Boolean)? = if (role.runsWorker) {
            { isWorkerReadyNow() }
        } else null
        fun startWorkers(): TurnWatchdog {
            synchronized(drainLock) { ensureWorkerAdmission() }
            return startCloudTurnWorkers(persistence, tokenStore, activeHub, environmentTerminalStore, terminalEvents)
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
                isReady = {
                    if (role.runsWorker) {
                        runReadinessChecks(
                            protocolVersion = protocolVersion,
                            isDraining = unavailable,
                            checkPostgres = database::isReady,
                            checkRedis = checkRedisReady,
                            checkTurnWakeupWorker = checkNotNull(workerReady),
                        ).status == "ready"
                    } else {
                        !unavailable()
                    }
                },
                isDraining = isDraining,
                sseStreams = { subscriptionsRef.get()?.snapshot()?.open ?: 0 },
            )
        }
        if (!role.runsApi) {
            val listener = CloudWorkerProbeServer {
                runReadinessChecks(
                    protocolVersion = protocolVersion,
                    isDraining = unavailable,
                    checkPostgres = database::isReady,
                    checkRedis = checkRedisReady,
                    checkTurnWakeupWorker = checkNotNull(workerReady),
                )
            }.also { probe = it }
            val port = listener.start(config.workerProbeHost, config.workerProbePort)
            val watchdog = startWorkers()
            return owner.block(CloudBackendHandle(port, false, activeHub.channel.backendInstanceId, activeHub, watchdog, effectiveRegistry))
        }

        // Only the API hosts OAuth, MCP, sessions and business transports.
        val mcpAuthorizing = checkNotNull(mcpObserver)
        backgroundScope.launch(CoroutineName("cloud-mcp-authorizing")) { mcpAuthorizing.observe() }
        val oauth = ProviderOAuth(providers, login)
        val mcpOAuth = owner.createMcpOAuthClient()
        val configurations = PostgresMcpServerStore.open(database, sharedRedis, namespace, mcpAuthorizing::notifyChanged)
        configurations.mcpRefresh.onUnknownOutcome = preseal::recordUnknownExternalEffect
        backgroundScope.launch(CoroutineName("cloud-mcp-configurations")) { configurations.observe() }
        val mcpBackgroundAdmission = object : McpBackgroundAdmission {
            override fun isDispatchAllowed(): Boolean = !preseal.isSealed
            override fun tryEnterBackground(): AutoCloseable? =
                preseal.tryEnter(PresealInFlightKind.BackgroundDispatch)
            override fun recordUnknownOutcome(code: String) =
                preseal.recordUnknownExternalEffect(code)
        }
        val remote = owner.remoteMcpService(
            settings = configurations.settings,
            store = configurations,
            refresher = mcpOAuth,
            bridge = environmentBridge.stdio,
            coordinator = configurations.mcpRefresh,
            backgroundAdmission = mcpBackgroundAdmission,
        ).also { service ->
            remoteService = service
            preseal.registerOnSealed { service.preseal() }
            preseal.registerOnReopened { service.reopenPreseal() }
        }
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
        val admission = CloudAdmission(owner, persistence::ensureAdmission, preseal = preseal)
        val catalogAdmission = CloudAdmission(catalogScope, persistence::ensureAdmission, preseal = preseal)
        // Session repository implements AgentControlTargetPort; PostgresDatabase supplies agentLocks.
        val controls = AgentControlSubmission(agents = repository, store = turnStore, checkAdmission = persistence::ensureAdmission)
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
            catalogChanges = persistence.unifiedSessionCatalogNonce,
            reviewer = database::reviewAgentTarget,
            checkAdmission = persistence::ensureAdmission,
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
                    if (preseal.isSealed) null
                    else providers.execution(currentUser()).resolveSessionTitleTarget()?.let(::CloudPreparedSessionTitleTarget)
                },
                sanitizeFailure = Throwable::forDiagnosticLog,
                acquireBackgroundLease = { preseal.tryEnter(PresealInFlightKind.BackgroundDispatch) },
            ),
        )
        val heads = turnStore.asTimelineHeadBus()
        val agent = AgentControlOperations(
            repository, turnStore, controls, checkNotNull(streamingReader), invocations, caller, acpBridges, persistence::ensureAdmission,
            environments = environments, headBus = heads, sessionTitles = sessions,
            reviewer = database::reviewAgentTarget,
        )
        val asks = AskOperations(repository, heads, invocations, caller, checkAdmission = persistence::ensureAdmission,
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
                        val delivery = SmtpDelivery(smtpConfig, preseal = preseal).also {
                            smtpDelivery = it
                            preseal.registerOnSealed { it.preseal() }
                            preseal.registerOnReopened { it.reopenPreseal() }
                        }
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
                val businessSubscriptions = CloudBusinessSubscriptions(owner, config, preseal = preseal).also {
                    subscriptionsRef.set(it)
                    preseal.registerOnSealed { it.preseal() }
                    preseal.registerOnReopened { it.reopenPreseal() }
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
                }
                val detachEnvTokenListener = activeHub.channel.inventory.addEnvironmentTokenRevocationListener { revokedIds ->
                    for (tokenId in revokedIds) {
                        businessSubscriptions.revokeDevice(tokenId)
                    }
                }

                val frontendErrorHookDispatcher = CloudFrontendErrorHookDispatcher(
                    parentScope = owner,
                    hooks = hookStore,
                    preseal = preseal,
                    executeHook = activeHub::executeFrontendErrorHook,
                ).also {
                    frontendHooks = it
                    preseal.registerOnSealed { it.preseal() }
                    preseal.registerOnReopened { it.reopenPreseal() }
                }
                val contextSourcesSnapshotStore = ContextSourcesSnapshotStore(
                    parentScope = owner,
                    clock = clock,
                ).also { store ->
                    preseal.registerOnSealed { store.preseal() }
                    preseal.registerOnReopened { store.reopenPreseal() }
                }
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
                    // Install outer pre-seal HTTP lifecycle strictly BEFORE StatusPages so leases
                    // cover CallFailed exception mapping and final response flush (P2-4).
                    installCloudPresealAdmissionGate(preseal)
                    installCloudHttpCompletionTracking()
                    installTrustedForwardedHeaders(trustedProxies)
                    installCloudJsonAndStatusPages()
                    installCloudCallObservabilityAndCompression()
                    installCloudSecurityAndAuthPlugins(config, trustedProxies, database, tokenStore, effectiveRegistry)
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
                            onBrowserSessionRevoked = { businessSubscriptions.revokeBrowser(it) },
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
                                backgroundScope.launch(CoroutineName("device-token-revocation-close")) {
                                    activeHub.channel.disconnectRevokedToken(id)
                                }
                            }
                            business.registerGlobalDomains(
                                admission, catalogAdmission, sessions, persistence.scheduleService, providers, unified, hookStore,
                                acpClientConfigService, acpUsage, shellCatalog,
                                mcp, mcpLogin, oauth, configurations, environmentConnectStore, environmentBridge,
                                { controls.observeTurnErrors().flowOn(userContextElement(it)) }, frontendErrorHookDispatcher::enqueue,
                                { persistence.observeOwnerCatalog(it) },
                                { persistence.observeOwnerCatalogInvalidations(it) },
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
                            // Legacy /api/cli is retired; unmatched /api/* falls through to installCloudStaticWebRoutes (426 before 404, no body read).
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
                                        onHandshakeFinished = call::releasePresealHttpLease,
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
                        if (preseal.isSealed) {
                            launch {
                                // Reserve headroom inside outer turnDrainTimeoutMs so inner join records
                                // timeout cleanly before outer cancellation, while outer timeout also
                                // records join timeout as a backstop (P2-3).
                                val innerJoinMs = if (config.turnDrainTimeoutMs > 2_000L) {
                                    config.turnDrainTimeoutMs - 1_000L
                                } else {
                                    config.turnDrainTimeoutMs
                                }
                                val drained = try {
                                    preseal.awaitInFlightZero(innerJoinMs.milliseconds)
                                } catch (cancelled: CancellationException) {
                                    if (preseal.isSealed && !preseal.snapshot().businessAdmissionDrained) {
                                        preseal.recordJoinTimeout()
                                    }
                                    throw cancelled
                                }
                                if (!drained) {
                                    preseal.recordJoinTimeout()
                                    serverLogger.error {
                                        "Cloud pre-seal in-flight join timed out; businessAdmissionDrained=false " +
                                            "snapshot=${preseal.snapshot()}"
                                    }
                                }
                            }
                        }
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
                        businessSubscriptions::reverifyUser,
                    ) { scope ->
                        businessSubscriptions.reverifyActive(scope)
                        serverLogger.debug { "business SSE capacity ${businessSubscriptions.snapshot()}" }
                    }
                }
                ensureAdmission()
                // Initial cold-boot evaluation already ran once at assemble() start; refresh without
                // re-entering initial bootstrap semantics (P1-1).
                preseal.refreshMarkerSync()
                preseal.startWatcher(backgroundScope)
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
    ): TurnWatchdog {
        val workerScope = checkNotNull(consumers)
        val turnScope = CoroutineScope(
            owner.coroutineContext + checkNotNull(executions) + CoroutineName("cloud-turn-execution") +
                (CloudTelemetry.active()?.turnObserver ?: EmptyCoroutineContext),
        )
        synchronized(drainLock) { ensureWorkerAdmission() }
        persistence.startScheduleRunner()
        val authPrune = workerScope.launch(CoroutineName("cloud-auth-prune")) { tokenStore.runExpiryCleanup() }
        val outboxWorker = WakeupOutboxWorker(
            database = database,
            scope = workerScope,
            turnStore = turnStore,
            wakeups = persistence.hints.outboxWakeups,
            admissionWindowMs = minOf(30_000L, (turnStore.deduplicationTtlMs / 2L).coerceAtLeast(1L)),
            onDeadLetterAlert = { agentId, commandId, reason ->
                serverLogger.error { "Wakeup outbox dead-lettered for agent=${agentId.value} commandId=$commandId reason=$reason" }
            },
            onStorageHandoff = ::closeWorkerAdmission,
        )
        val terminalReaper = environmentTerminalStore.startLeaseReaper(
            scope = workerScope,
            events = terminalEvents,
            onStorageHandoff = ::closeWorkerAdmission,
        ) { env, ref ->
            activeHub.dispatchTerminalKill(env, ref)
        }
        val onTurnSettled: suspend (AgentId, AgentTurnSettlement) -> Unit = { agentId, settlement ->
            settlement.updatedHead?.let { head -> persistence.notifyTurnAskWithdrawn(agentId, head) }
        }
        val unclosedScanner = startUnclosedTurnFallbackScanner(
            workerScope,
            database,
            turnStore,
            onTurnSettled = onTurnSettled,
            onStorageHandoff = ::closeWorkerAdmission,
        )
        val managedRetention = if (config.turnManagedRetention) {
            check(turnStore.managedRetention) {
                "Managed turn retention requires a managed RedisTurnStoreHandle."
            }
            startManagedRetentionScanner(
                scope = workerScope,
                database = database,
                turnStore = turnStore,
                onStorageHandoff = ::closeWorkerAdmission,
            )
        } else {
            null
        }
        val watchdog = TurnWatchdog(
            turnStore = turnStore,
            activeOwner = database::activeAgentOwner,
            inspectEntry = { entry ->
                inspectClaimedPostgresAgentSnapshot(database, entry, turnStore, onTurnSettled = onTurnSettled).also {
                    runCatching {
                        activeHub.acp.reconcileWatchdogSettled(entry.agentId, entry.expiredTurn?.leaseId?.value)
                    }.onFailure { failure ->
                        if (failure is CancellationException || failure is StorageHandoff) throw failure
                        serverLogger.warn(failure.forDiagnosticLog()) {
                            "Failed to reconcile settled ACP call record for agent=${entry.agentId.value}."
                        }
                    }
                }
            },
            onStorageHandoff = ::closeWorkerAdmission,
        )
        val worker = TurnWakeupWorker(
            source = checkNotNull(turnWakeupSource),
            prefetch = config.turnWakeupPrefetch,
            activeOwner = { agentId ->
                ensureWorkerAdmission()
                database.activeAgentOwner(agentId)
            },
            onStorageHandoff = ::closeWorkerAdmission,
        ) { agentId ->
            ensureWorkerAdmission()
            handleCloudTurnWakeup(
                agentId = agentId,
                turnStore = turnStore,
                sessionRepository = persistence.sessions,
                turnScope = turnScope,
                turnLauncher = rootTurnLauncher,
                onStorageHandoff = ::closeWorkerAdmission,
            )
        }
        val wakeupJob = workerScope.launch(CoroutineName("cloud-turn-wakeup-worker")) {
            worker.run()
            if (!draining && !workerAdmissionClosed) error("Turn wakeup consumer exited unexpectedly.")
        }
        val watchdogLoopJob = workerScope.launch(CoroutineName("cloud-turn-watchdog")) {
            watchdog.runLoop(config.turnWatchdogIntervalMs)
            if (!draining && !workerAdmissionClosed) error("Turn watchdog exited unexpectedly.")
        }
        val drainedConcurrently = synchronized(drainLock) {
            authPruneJob = authPrune
            wakeupOutboxWorker = outboxWorker
            terminalReaperJob = terminalReaper
            unclosedScannerJob = unclosedScanner
            managedRetentionJob = managedRetention
            wakeupWorkerJob = wakeupJob
            watchdogJob = watchdogLoopJob
            if (draining || workerAdmissionClosed) {
                true
            } else {
                workersStarted = true
                false
            }
        }
        if (drainedConcurrently) {
            persistence.beginScheduleDrain()
            workerScope.cancel()
            throw BackendStopping()
        }
        return watchdog
    }
}

private class CloudPreparedSessionTitleTarget(
    val target: SessionTitleTarget,
) : PreparedSessionTitleTarget(
    config = target.config,
    catalogIdentity = target.catalogIdentity,
    rowSource = target.rowSource,
)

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
