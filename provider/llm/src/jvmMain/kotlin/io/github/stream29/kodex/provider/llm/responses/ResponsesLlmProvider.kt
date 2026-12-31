package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.provider.llm.acp.AcpBranchIdentity
import io.github.stream29.kodex.provider.llm.acp.resolvePendingEmptyByGroup
import io.github.stream29.kodex.provider.llm.openai.*
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.ext.*

import io.github.stream29.kodex.agentcontext.prefix.render.renderBuiltIn
import io.github.stream29.kodex.agentruntime.contract.observeTurnWork
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstate.contract.allowsCompactionPhase
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.OpenAiHttpStreamException
import io.github.stream29.kodex.openai.client.OpenAiModerationBlockedException
import io.github.stream29.kodex.openai.client.OpenAiRetryableStreamException
import io.github.stream29.kodex.openai.client.OpenAiWebSocketUnknownOutcomeException
import io.github.stream29.kodex.openai.client.ResponsesRequestTrace
import io.github.stream29.kodex.openai.client.explicitModerationReason
import io.github.stream29.kodex.openai.client.isRetryableHttpFailure
import io.github.stream29.kodex.openai.client.isRetryableProtocolReason
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.RemoteCompactionPurpose
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesDispatch
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesRequestMode
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesTransport
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesWireSelection
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.openai.client.contract.OpenAiSelfFormattedFailure
import io.github.stream29.kodex.openai.client.contract.formatOpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.openai.client.contract.collectResponseEvents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.random.Random
import java.security.MessageDigest

/** Responses protocol operations over a fenced turn. The runtime owns the client and turn lease. */
internal class ResponsesLlmProvider(
    private val client: OpenAiClient,
    private val toolSpecs: List<ToolSpec> = emptyList(),
    private val providerResolver: (suspend (String) -> ProviderExecutionTarget?)? = null,
    private val clock: Clock = Clock.System,
    private val defaultProtocol: OpenAiResponsesProtocol = OpenAiResponsesProtocol.Unknown,
) : LlmProtocol, AutoCloseable {
    private var openAiSession: ResponsesTurnSession? = null
    private var openAiSessionCatalogIdentity: Any? = null
    private var confirmedUsage: Pair<ResponsesTurnScopeIdentity, ResponsesTurnUsageCommit>? = null
    private var activeWsBaselineScope: Pair<ResponsesTurnScopeIdentity, Long>? = null

    private fun sessionFor(protocol: OpenAiResponsesProtocol, catalogIdentity: Any?): ResponsesTurnSession? {
        if (protocol.policy !== OpenAiResponses) {
            activeWsBaselineScope = null
            openAiSession?.reset()
            return null
        }
        if (openAiSession != null && openAiSessionCatalogIdentity !== catalogIdentity) {
            confirmedUsage = null
            activeWsBaselineScope = null
            openAiSession?.close()
            openAiSession = null
            openAiSessionCatalogIdentity = null
        }
        return openAiSession ?: ResponsesTurnSession(client).also {
            openAiSession = it
            openAiSessionCatalogIdentity = catalogIdentity
        }
    }

    private fun finishTurnSessionWithoutBaseline(turnSession: ResponsesTurnSession?, requestToken: Long?) {
        activeWsBaselineScope = null
        if (requestToken != null) {
            turnSession?.finishWithoutBaseline(requestToken)
        }
    }

    fun resetTurnSession() {
        confirmedUsage = null
        activeWsBaselineScope = null
        openAiSession?.reset()
    }

    override fun close() {
        confirmedUsage = null
        activeWsBaselineScope = null
        openAiSessionCatalogIdentity = null
        openAiSession?.close()
        openAiSession = null
    }

    override val replay: SwitchCodec = ResponsesSwitchCodec(
        tools = toolSpecs,
        protocol = defaultProtocol,
        providerResolver = providerResolver,
    )

    private class ResponsesSamplingState(
        var frontier: MainTrackFrontier,
        var settingsEntry: IndexedAgentCommit,
        var settings: KodexAgentSettings,
        var runner: AgentRunnerSettings.Responses,
        val providerId: String,
        val startedAt: String,
        val trace: ResponsesRequestTrace,
        val logicalId: String,
        val budget: AutoMaintenanceBudget = AutoMaintenanceBudget(),
        val exitEvidence: ResponsesExitEvidence = ResponsesExitEvidence(),
        var retries: Int = 0,
        var assessedRecovery: Boolean = false,
        var evidence: SamplingEvidence? = null,
        var prepared: ResponsesBinding? = null,
        val compactionFallback: LocalCompactionFallback = LocalCompactionFallback(budget),
        var recoveredMissingWsContinuation: Boolean = false,
        var everAttempted: Boolean = false,
        var sentAnyAttempt: Boolean = false,
        var logicalIdHasUnknown: Boolean = false,
        var logicalIdHasUnprovenDispatch: Boolean = false,
        var logicalIdHasUnprovenUnknown: Boolean = false,
        var emittedVisibleOutput: Boolean = false,
        var submitted: Boolean = false,
        var exitFailure: Throwable? = null,
        var lastAttemptRejected: Boolean = false,
        var lastAttemptZeroSent: Boolean = false,
        var observationFinalized: Boolean = false,
    ) : SamplingContinuation {
        fun observations(outcome: String, reason: String? = null, includeAttempts: Boolean = true): ResponsesRequestDiagnostics =
            ResponsesRequestDiagnostics(
                logicalId, providerId, startedAt, trace.durationNs(), outcome,
                if (includeAttempts) trace.snapshot() else emptyList(), reason,
            )

        fun standalone(summary: ResponsesRequestDiagnostics): StableResponsesObservation =
            StableResponsesObservation(TokenCountDiagnostics(
                turnId = settings.turnId, windowId = settings.windowId,
                requestedModel = prepared?.config?.model?.value ?: runner.providerConfig.model.value,
                responses = summary,
            ))
    }

    private suspend fun finalizeUnfinishedObservation(
        host: ModelRequest,
        state: ResponsesSamplingState,
        exitFailure: Throwable?,
    ) {
        if (state.observationFinalized || !state.everAttempted || state.submitted) return
        state.observationFinalized = true
        val summary = state.observations(
            when {
                state.logicalIdHasUnknown -> "OutcomeUnconfirmed"
                state.lastAttemptRejected || state.lastAttemptZeroSent -> "Rejected"
                else -> "OutcomeUnconfirmed"
            },
            exitFailure?.javaClass?.simpleName ?: "Preempted",
        )
        withContext(NonCancellable) {
            // A failed diagnostic write (including a lost lease) must not replace the real failure.
            val write = runCatching { host.recordResponsesObservation(state.standalone(summary)) }
            runCatching {
                state.exitEvidence.attach(exitFailure, state.prepared, summary.outcome, write.isSuccess)
            }
        }
    }

    override suspend fun abandonSampling(host: ModelRequest, continuation: SamplingContinuation) {
        val state = continuation as? ResponsesSamplingState ?: return
        finalizeUnfinishedObservation(host, state, state.exitFailure)
    }

    override suspend fun requestLlmStep(
        host: ModelRequest,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
        continuation: SamplingContinuation?,
    ): SamplingOutcome = requestLlmStep(host, turn, prefix, continuation, budget = null)

    override suspend fun requestLlmStep(
        host: ModelRequest,
        turn: ProviderTurn,
        prefix: AgentContextPrefixSource,
        continuation: SamplingContinuation?,
        budget: AutoMaintenanceBudget?,
    ): SamplingOutcome {
        val prior = continuation as? ResponsesSamplingState
        fun preemptedOutcome(): SamplingOutcome = SamplingOutcome.Finished(
            ModelResponse(if (prior?.sentAnyAttempt == true) RequestFinish.Continue else RequestFinish.Deferred, null),
        )
        return withSamplingPreemptionGate(
            host = host,
            label = "Responses",
            onInitialPreempted = {
                if (prior != null) finalizeUnfinishedObservation(host, prior, exitFailure = null)
                preemptedOutcome()
            },
        ) { gate ->
            requestStep(
                host = host,
                prefix = prefix,
                prior = prior,
                budget = budget,
                isPreempted = { gate.isPreempted },
                tryWinCommit = gate::tryWinCommit,
                runPreemptable = gate::runPreemptable,
            )
        }
    }

    override suspend fun maintainContext(
        host: ModelRequest,
        prefix: AgentContextPrefixSource,
        point: AutoMaintenancePoint,
        budget: AutoMaintenanceBudget,
        incomingEvents: List<AgentCommit.Steerable>,
    ): AutoMaintenanceOutcome {
        host.requireActiveTurn()
        val frontier = host.currentFrontier()
        val storage = host.storage
        if (frontier.mainTrackIndex <= 0L) return AutoMaintenanceOutcome.NoOp
        val phase = storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex)
        if (!phase.allowsCompactionPhase) return AutoMaintenanceOutcome.NoOp
        val headIndex = storage.contentHeadAt(frontier)
        if (headIndex <= 0L || budget.handoffWrites >= 2) return AutoMaintenanceOutcome.NoOp
        val settingsEntry = storage.responsesSettingsEntry(frontier)
        val settings = settingsEntry.commit as KodexAgentSettings
        val runner = settings.responsesRunner()
        val modelWindow = storage.modelWindowAt(
            TimelineHead(frontier.revertClock, headIndex),
            ResponsesWindowTypes,
        )
        val originalRequiresImage = modelWindow.checkpoint?.commit?.containsImageInput() == true ||
            modelWindow.suffix.containsImageRowInput()
        // Never block Steer admission or Final exit on network/catalog initialization.
        val binding = tryResolveResponsesBinding(
            settings,
            providerResolver?.invoke(runner.providerConfig.providerId),
            requireImage = false,
        ) ?: return AutoMaintenanceOutcome.NoOp
        val renderedPrefix = try {
            prefix.resolve(settings).renderBuiltIn()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure.isNonSwallowableCompactionControlFailure()) throw failure
            failure.cause?.let { if (it.isNonSwallowableCompactionControlFailure()) throw it }
            return AutoMaintenanceOutcome.NoOp
        }
        val limit = binding.threshold
        val capacity = binding.ceiling(budget)
        val handoffLimit = binding.handoffLimit(budget)
        val canAutoCompact = binding.compactionMode != ResponsesCompactionMode.Disabled
        val incomingCost = if (incomingEvents.isNotEmpty()) {
            estimateResponsesSuffixTokens(incomingEvents, binding.protocol, storage.agentId, frontier.revertClock.value)
        } else 0L
        val scopeIdentity = binding.executionTarget.turnScopeIdentity(frontier, settings, binding.config)
        if (confirmedUsage?.first != scopeIdentity) confirmedUsage = null
        val replay = ResponsesWindow(
            settings = settings,
            config = binding.config,
            protocol = binding.protocol,
            prefix = renderedPrefix,
            tools = toolSpecs,
            agent = storage.agentId,
            epoch = frontier.revertClock.value,
            checkpointPosition = modelWindow.checkpoint?.position,
            privateInvalidThrough = settings.privateInvalidThrough,
            privateBindingGeneration = binding.executionTarget.privateBindingGeneration,
        )
        val pendingByFinalGroup = storage.resolvePendingEmptyByGroup(modelWindow, frontier.revertClock)
        val projectedCost = try {
            replay.project(
                modelWindow.responsesSlots(
                    branch = storage.agentId?.let { AcpBranchIdentity(it, frontier.revertClock) },
                    pendingEmptyAtGroup = { groupIndex -> pendingByFinalGroup[groupIndex] == true },
                ),
            ).cost(binding.protocol)
        } catch (failure: ReplayProjectionFailure) {
            if (failure.position < 0) throw failure
            null
        }
        val unreadable = projectedCost == null || originalRequiresImage && !binding.supportsImage
        val baseUsage = try {
            val estimate = modelWindow.estimatedContextTokens(
                frontier = frontier,
                headIndex = headIndex,
                settingsEntry = settingsEntry,
                settings = settings,
                binding = binding,
                agentId = storage.agentId,
            )?.takeIf {
                !prefix.hasRemoteWorkspace || it.matchesRemoteUsage(
                    confirmed = confirmedUsage?.second,
                    revertClock = frontier.revertClock.value,
                    instructions = responsesRequestInstructions(settings, renderedPrefix),
                )
            }?.totalTokens
            estimate ?: projectedCost ?: 0L
        } catch (failure: ReplayProjectionFailure) {
            if (failure.position < 0) throw failure
            projectedCost ?: 0L
        }
        val effectiveUsage = baseUsage.coerceAtMost(Long.MAX_VALUE - incomingCost) + incomingCost
        val overSoft = canAutoCompact && limit != null && effectiveUsage >= limit
        val overHard = unreadable || capacity != null &&
            (effectiveUsage > capacity || (projectedCost ?: 0L) > capacity - incomingCost)
        if (!overSoft && !overHard) return AutoMaintenanceOutcome.NoOp
        val noImprovementKey =
            "${frontier.revertClock.value}:$headIndex:${modelWindow.checkpoint?.position}:${point.name}:" +
                "${binding.costDomain}:${binding.compactionMode}:$limit:$capacity:$incomingCost"
        if (budget.lastNoImprovementKey == noImprovementKey) return AutoMaintenanceOutcome.NoOp
        val fallback = LocalCompactionFallback(budget)
        suspend fun runLocal(): Long? = fallback.historyHandoff {
            host.replaceResponsesWindow(
                frontier = frontier,
                settings = settings,
                config = binding.config,
                protocol = binding.protocol,
                prefix = renderedPrefix,
                tools = toolSpecs,
                limit = limit.takeIf { canAutoCompact },
                cause = when {
                    unreadable -> HandoffCause.Unreadable
                    binding.costDomain in budget.rejectedCosts && overHard -> HandoffCause.Rejected
                    else -> HandoffCause.Soft
                },
                automatic = true,
                writes = fallback.handoffWrites,
                capacity = handoffLimit?.let { if (incomingCost in 1L until it) it - incomingCost else it },
                beforeCommit = { writeRequiresImage ->
                    revalidate(settings, binding, BindingEntry.MaintenanceCheck, requireImage = writeRequiresImage)
                },
                allowImages = binding.supportsImage,
                privateBindingGeneration = binding.executionTarget.privateBindingGeneration,
            )
        }
        val changed = when {
            overHard -> runLocal() != null
            point == AutoMaintenancePoint.BeforeConsumeSteer || binding.compactionMode is ResponsesCompactionMode.LocalSummary ->
                !fallback.usingHistoryHandoff && runLocal() != null
            else -> fallback.tryPreCompaction(
                host = host,
                frontier = frontier,
                primaryCompact = {
                    compactAt(
                        host = host,
                        frontier = frontier,
                        settingsEntry = settingsEntry,
                        settings = settings,
                        binding = binding,
                        revalidate = { currentSettings, requireImage ->
                            revalidate(currentSettings, binding, BindingEntry.MaintenanceCheck, requireImage = requireImage)
                        },
                        trigger = CompactionTrigger.Auto,
                        reason = CompactionReason.ContextLimit,
                        phase = CompactionPhase.StandaloneTurn,
                        renderedPrefix = renderedPrefix,
                        cause = HandoffCause.Soft,
                        fallback = fallback,
                        initialRequiresImage = originalRequiresImage,
                        handoffCapacity = handoffLimit,
                        allowEncryptedCompactionSelfHeal = !budget.cipherRecoveryAttempted,
                        onHealedEncryptedCompaction = { budget.cipherRecoveryAttempted = true },
                        frozenHeadIndex = headIndex,
                        frozenWindow = modelWindow,
                    )
                },
                onPrimaryFailure = { failure ->
                    ResponsesCompactionLogger.warn(failure) {
                        "Automatic maintenance failed at ${point.name} (agent=${storage.agentId}, provider=${binding.providerId})."
                    }
                },
                onUnavailable = { !fallback.usingHistoryHandoff && runLocal() != null },
            )
        }
        return if (changed) {
            resetTurnSession()
            AutoMaintenanceOutcome.Compacted
        } else {
            budget.lastNoImprovementKey = noImprovementKey
            AutoMaintenanceOutcome.NoOp
        }
    }

    private suspend fun requestStep(
        host: ModelRequest,
        prefix: AgentContextPrefixSource,
        prior: ResponsesSamplingState?,
        budget: AutoMaintenanceBudget?,
        isPreempted: () -> Boolean,
        tryWinCommit: () -> Boolean,
        runPreemptable: suspend (suspend () -> Any?) -> Any?,
    ): SamplingOutcome {
        val storage = host.storage
        val state = if (prior != null) {
            val actualFrontier = host.currentFrontier()
            if (actualFrontier != prior.frontier) {
                finalizeUnfinishedObservation(host, prior, exitFailure = null)
                return SamplingOutcome.Finished(
                    ModelResponse(if (prior.sentAnyAttempt) RequestFinish.Continue else RequestFinish.Deferred, null),
                )
            }
            prior
        } else {
            val frontier = host.captureFrontier()
            val settingsEntry = storage.responsesSettingsEntry(frontier)
            val settings = settingsEntry.commit as KodexAgentSettings
            val runner = settings.responsesRunner()
            val providerId = runner.providerConfig.providerId
            ResponsesSamplingState(
                frontier = frontier,
                settingsEntry = settingsEntry,
                settings = settings,
                runner = runner,
                providerId = providerId,
                startedAt = clock.now().toString(),
                trace = ResponsesRequestTrace(providerId),
                logicalId = java.util.UUID.randomUUID().toString(),
                budget = budget ?: AutoMaintenanceBudget(),
            )
        }
        var expectedFrontier: MainTrackFrontier? = state.frontier
        val compactionFallback = state.compactionFallback
        var yielding = false

        fun preemptedFinish(): RequestFinish =
            if (state.sentAnyAttempt) RequestFinish.Continue else RequestFinish.Deferred

        fun preemptedOutcome(): SamplingOutcome =
            SamplingOutcome.Finished(ModelResponse(preemptedFinish(), null))

        fun yieldOutcome(reason: SamplingYieldReason, retryDelayMs: Long? = null): SamplingOutcome {
            yielding = true
            return SamplingOutcome.Yield(
                reason = reason,
                attempted = state.sentAnyAttempt,
                retryDelayMs = retryDelayMs,
                continuation = state,
            )
        }

        suspend fun <T> preemptable(block: suspend () -> T): T {
            @Suppress("UNCHECKED_CAST")
            return runPreemptable { block() } as T
        }

        try {
            if (isPreempted()) return preemptedOutcome()
            state.trace.preparingRequest()
            expectedFrontier = state.frontier
            val headIndex = storage.contentHeadAt(state.frontier)
            val modelWindow = storage.modelWindowAt(
                TimelineHead(state.frontier.revertClock, headIndex),
                ResponsesWindowTypes,
            )
            val windowRequiresImage = modelWindow.checkpoint?.commit?.containsImageInput() == true ||
                modelWindow.suffix.containsImageRowInput()
            val binding = state.prepared?.also {
                revalidate(state.settings, it, BindingEntry.SamplingCheck, requireImage = false)
            }
                ?: preemptable { resolveInitialBinding(state.settings, requireImage = false) }.also { state.prepared = it }
            val target = binding.executionTarget
            val config = binding.config
            val protocol = binding.protocol
            val turnSession = sessionFor(protocol, target.catalogIdentity)
            val limit = binding.threshold
            val canAutoCompact = binding.compactionMode != ResponsesCompactionMode.Disabled
            val renderedPrefix = preemptable {
                currentCoroutineContext().ensureActive()
                if (isPreempted() || host.hasValidPreemptingControl()) {
                    throw SamplingPreemptedCancellation("Responses sampling preempted.")
                }
                val resolved = prefix.resolve(state.settings).renderBuiltIn()
                currentCoroutineContext().ensureActive()
                host.requireActiveTurn()
                val currentFrontier = host.currentFrontier()
                if (currentFrontier != state.frontier) {
                    throw MainTrackFrontierMismatchException(
                        state.frontier.turnClock, state.frontier.mainTrackIndex, currentFrontier,
                    )
                }
                revalidate(state.settings, binding, BindingEntry.SamplingCheck, requireImage = false)
                currentCoroutineContext().ensureActive()
                host.requireActiveTurn()
                if (isPreempted() || host.hasValidPreemptingControl()) {
                    throw SamplingPreemptedCancellation("Responses sampling preempted.")
                }
                resolved
            }
            val hasRemoteWorkspace = prefix.hasRemoteWorkspace
            val replay = ResponsesWindow(
                settings = state.settings,
                config = config,
                protocol = protocol,
                prefix = renderedPrefix,
                tools = toolSpecs,
                agent = storage.agentId,
                epoch = state.frontier.revertClock.value,
                checkpointPosition = modelWindow.checkpoint?.position,
                privateInvalidThrough = state.settings.privateInvalidThrough,
                privateBindingGeneration = binding.executionTarget.privateBindingGeneration,
            )
            val pendingByFinalGroup = storage.resolvePendingEmptyByGroup(modelWindow, state.frontier.revertClock)
            val slots = modelWindow.responsesSlots(
                branch = storage.agentId?.let { AcpBranchIdentity(it, state.frontier.revertClock) },
                pendingEmptyAtGroup = { groupIndex -> pendingByFinalGroup[groupIndex] == true },
            )
            val slotsRequireImage = windowRequiresImage || slots.containsImageInput()
            suspend fun refreshAfterCompaction() {
                resetTurnSession()
                state.frontier = host.captureFrontier()
                expectedFrontier = state.frontier
                state.settingsEntry = storage.responsesSettingsEntry(state.frontier)
                state.settings = state.settingsEntry.commit as KodexAgentSettings
                state.runner = state.settings.responsesRunner()
            }
            // Selection and dispatch use the same inclusive bound on the full projection.
            // Read it again on recovery: this attempt may just have recorded a rejection.
            fun requestCeiling(): Long? = binding.ceiling(state.budget)
            suspend fun localReplacement(cause: HandoffCause): Boolean {
                resetTurnSession()
                revalidate(state.settings, binding, BindingEntry.RequestWindowCheck, requireImage = false)
                return compactionFallback.historyHandoff {
                    host.replaceResponsesWindow(
                        frontier = state.frontier,
                        settings = state.settings,
                        config = config,
                        protocol = protocol,
                        prefix = renderedPrefix,
                        tools = toolSpecs,
                        limit = limit.takeIf { canAutoCompact },
                        cause = cause,
                        automatic = true,
                        writes = compactionFallback.handoffWrites,
                        capacity = binding.handoffLimit(state.budget),
                        beforeCommit = { writeRequiresImage ->
                            revalidate(
                                state.settings, binding, BindingEntry.RequestWindowCheck,
                                requireImage = writeRequiresImage,
                            )
                        },
                        allowImages = binding.supportsImage,
                        privateBindingGeneration = binding.executionTarget.privateBindingGeneration,
                    )
                } != null
            }
            suspend fun revokeSentPrivateContent(): Boolean {
                resetTurnSession()
                host.requireActiveTurn()
                val frozenThrough = if (headIndex > 0L) {
                    storage.getLastCommitsIn(
                        headIndex..headIndex,
                        limit = 1,
                        expectedRevertClock = state.frontier.revertClock,
                    ).lastOrNull()?.position
                } else {
                    null
                } ?: return false
                val (nextFrontier, nextSettingsEntry) = persistPrivateInvalidThrough(
                    host = host,
                    initialFrontier = state.frontier,
                    initialSettingsEntry = state.settingsEntry,
                    initialSettings = state.settings,
                    targetThrough = frozenThrough,
                    beforeWrite = { revalidate(state.settings, binding, BindingEntry.RequestWindowCheck, false) },
                )
                state.frontier = nextFrontier
                expectedFrontier = nextFrontier
                state.settingsEntry = nextSettingsEntry
                state.settings = nextSettingsEntry.commit as KodexAgentSettings
                state.runner = state.settings.responsesRunner()
                return true
            }
            suspend fun compactForRequest(cause: HandoffCause, originalRequiresImage: Boolean): Long? {
                resetTurnSession()
                return compactAt(
                    host = host,
                    frontier = state.frontier,
                    settingsEntry = state.settingsEntry,
                    settings = state.settings,
                    binding = binding,
                    revalidate = { currentSettings, requireImage ->
                        revalidate(currentSettings, binding, BindingEntry.RequestWindowCheck, requireImage = requireImage)
                    },
                    trigger = CompactionTrigger.Auto,
                    reason = CompactionReason.ContextLimit,
                    phase = CompactionPhase.MidTurn,
                    renderedPrefix = renderedPrefix,
                    cause = cause,
                    fallback = compactionFallback,
                    handoffCapacity = binding.handoffLimit(state.budget),
                    initialRequiresImage = originalRequiresImage,
                    allowEncryptedCompactionSelfHeal = !state.budget.cipherRecoveryAttempted,
                    onHealedEncryptedCompaction = { state.budget.cipherRecoveryAttempted = true },
                    onSettingsUpdated = { nextFrontier, nextSettingsEntry ->
                        state.frontier = nextFrontier
                        expectedFrontier = nextFrontier
                        state.settingsEntry = nextSettingsEntry
                        state.settings = nextSettingsEntry.commit as KodexAgentSettings
                        state.runner = state.settings.responsesRunner()
                    },
                )
            }
            suspend fun changeWindow(changed: Boolean): Boolean {
                if (!changed) return false
                refreshAfterCompaction()
                return true
            }
            val isPureEmptyHandoff = slots.work.isEmpty() && modelWindow.checkpoint?.commit.let {
                it is CompactionPoint.Handoff && it.retainedItems.isEmpty()
            }
            val request = try {
                replay.project(slots)
            } catch (failure: ReplayProjectionFailure) {
                if (failure.position < 0 || isPureEmptyHandoff) throw failure
                if (!changeWindow(localReplacement(HandoffCause.Unreadable))) throw failure
                return yieldOutcome(SamplingYieldReason.WindowMaintenance)
            }
            val requestRequiresImage = slotsRequireImage || request.containsImageInput()
            if (requestRequiresImage && !binding.supportsImage && changeWindow(localReplacement(HandoffCause.Unreadable))) {
                return yieldOutcome(SamplingYieldReason.WindowMaintenance)
            }
            revalidate(state.settings, binding, BindingEntry.SamplingCheck, requireImage = requestRequiresImage)
            suspend fun recoverFromContextLengthExceeded(): Boolean {
                if (isPureEmptyHandoff) return false
                val changed = when (binding.compactionMode) {
                    ResponsesCompactionMode.Disabled,
                    is ResponsesCompactionMode.LocalSummary,
                    -> localReplacement(HandoffCause.Rejected)
                    ResponsesCompactionMode.RemoteV2 -> compactionFallback.tryPreCompaction(
                        host = host,
                        frontier = state.frontier,
                        primaryCompact = { compactForRequest(HandoffCause.Rejected, requestRequiresImage) },
                        onPrimaryFailure = { failure ->
                            ResponsesCompactionLogger.warn(failure) { "Remote compaction failed; using protected history." }
                        },
                        onUnavailable = { localReplacement(HandoffCause.Rejected) },
                    )
                }
                return changeWindow(changed)
            }
            val requestCost = request.cost(protocol)
            val ceiling = requestCeiling()
            if (ceiling != null && requestCost > ceiling) {
                val rejected = binding.costDomain in state.budget.rejectedCosts
                val cause = if (rejected) HandoffCause.Rejected else HandoffCause.Soft
                if (!isPureEmptyHandoff && changeWindow(localReplacement(cause))) {
                    return yieldOutcome(SamplingYieldReason.WindowMaintenance)
                }
                throw ProviderUnavailableException(
                    state.providerId,
                    if (rejected) {
                        "The request cannot shrink below its previous rejection cost."
                    } else {
                        "The fixed request cannot fit the remaining context budget."
                    },
                )
            }
            // Complete unreadable/image/hard-limit maintenance first, then adjudicate whether sampling may send.
            if (!state.assessedRecovery) {
                val sampling = storage.samplingRecoveryForSend(state.frontier, state.settings)
                state.evidence = sampling
                val initialMutability = if (request.tools.all(ToolSpec::isLocalToolProposalOnly)) {
                    RemoteEffectMutability.Pure
                } else {
                    RemoteEffectMutability.Stateful
                }
                val initialRetries = sampling.decide(initialMutability, MAX_RETRIES).requireRetries("Responses")
                runCatching { state.exitEvidence.start(initialRetries, sampling.unconfirmed.size) }
                state.retries = maxOf(state.retries, initialRetries)
                state.assessedRecovery = true
            } else {
                val unconfirmedIds = buildList {
                    addAll(state.evidence?.unconfirmed.orEmpty())
                    if ((state.logicalIdHasUnknown || state.emittedVisibleOutput) && state.logicalId !in this) {
                        add(state.logicalId)
                    }
                }
                val priorUnprovenFence = state.evidence?.hasUnprovenDispatch == true ||
                    state.logicalIdHasUnprovenUnknown ||
                    (state.logicalIdHasUnprovenDispatch && state.logicalIdHasUnknown)
                if (state.emittedVisibleOutput || priorUnprovenFence) {
                    SamplingRecoveryDecision.FenceRemoteUnconfirmed(unconfirmedIds).requireRetries("Responses")
                }
                if (state.retries > MAX_RETRIES) {
                    SamplingRecoveryDecision.FenceBudgetExhausted(state.retries, MAX_RETRIES)
                        .requireRetries("Responses")
                }
            }
            val attemptRetries = state.retries
            val scopeIdentity = target.turnScopeIdentity(state.frontier, state.settings, config)
            if (confirmedUsage?.first != scopeIdentity) confirmedUsage = null
            val step = runCatching {
                ResponsesExitStep(
                    attemptRetries, state.budget.primaryCompactionAttempted, state.budget.handoffWrites,
                    requestCost, state.trace.snapshot().size,
                )
            }.getOrNull()
            val finish = try {
                preemptable { withContext(state.trace) {
                    host.withStreamingOutput {
                        val result = sample(
                            sink = this,
                            host = host,
                            frontier = state.frontier,
                            settings = state.settings,
                            runner = state.runner,
                            config = config,
                            executionTarget = target,
                            scopeIdentity = scopeIdentity,
                            request = request,
                            turnSession = turnSession,
                            beforeCreateResponse = { branchProven ->
                                currentCoroutineContext().ensureActive()
                                if (isPreempted() || host.hasValidPreemptingControl()) {
                                    throw SamplingPreemptedCancellation("Responses sampling preempted.")
                                }
                                revalidate(state.settings, binding, BindingEntry.SamplingCheck, requireImage = requestRequiresImage)
                                val branchReason = if (branchProven) {
                                    RESPONSES_BRANCH_PROVEN_REASON
                                } else {
                                    RESPONSES_BRANCH_UNPROVEN_REASON
                                }
                                // This non-main-track receipt survives a crash without changing the sampled frontier.
                                host.commit(
                                    state.frontier,
                                    listOf(
                                        state.standalone(
                                            pendingDispatch(
                                                id = state.logicalId,
                                                provider = state.providerId,
                                                startedAt = state.startedAt,
                                                durationNs = state.trace.durationNs(),
                                                reason = branchReason,
                                            ),
                                        ),
                                    ),
                                    replayThrough = headIndex,
                                )
                                state.everAttempted = true
                                state.lastAttemptRejected = false
                                state.lastAttemptZeroSent = false
                                state.retries += 1
                                if (!branchProven) {
                                    state.logicalIdHasUnprovenDispatch = true
                                }
                                host.requireActiveTurn()
                                if (isPreempted()) throw SamplingPreemptedCancellation("Responses sampling preempted.")
                            },
                            beforeSend = {
                                currentCoroutineContext().ensureActive()
                                host.requireActiveTurn()
                                if (isPreempted() || host.hasValidPreemptingControl()) {
                                    throw SamplingPreemptedCancellation("Responses sampling preempted.")
                                }
                                revalidate(state.settings, binding, BindingEntry.SamplingCheck, requireImage = requestRequiresImage)
                            },
                            onSent = {
                                state.sentAnyAttempt = true
                            },
                            onZeroSentRejected = {
                                state.lastAttemptZeroSent = true
                            },
                        )
                        var tokenSettled = false
                        var usageCommit: ResponsesTurnUsageCommit? = null
                        val hasPendingTools = try {
                            if (isPreempted() || host.hasValidPreemptingControl()) {
                                finishTurnSessionWithoutBaseline(turnSession, result.requestToken)
                                tokenSettled = true
                                return@withStreamingOutput preemptedFinish()
                            }
                            // Serialize preemption win vs closed-batch commit win on the single request gate.
                            if (!tryWinCommit()) {
                                finishTurnSessionWithoutBaseline(turnSession, result.requestToken)
                                tokenSettled = true
                                currentCoroutineContext().ensureActive()
                                return@withStreamingOutput preemptedFinish()
                            }
                            // Publish the closed call set, model output, cursor and observations in one fenced batch.
                            // A failed attempt therefore cannot hand off a partial call set or duplicate history on replay.
                            val (stableCommits, drafts) = responseCommits(
                                result.items, protocol, toolSpecs, endsTurn = result.response.endTurn != false,
                            )
                            val summary = state.observations("Success")
                            val diagnostics = result.diagnostics(state.settings, config, summary)
                            revalidate(state.settings, binding, BindingEntry.SamplingCheck, requestRequiresImage)
                            val meta = result.requestMeta(
                                retries = attemptRetries,
                                diagnostics = diagnostics,
                                privateBinding = replay.currentPrivateBinding().takeIf {
                                    stableCommits.any { it.containsPrivateContent() }
                                },
                            )
                            val batch = stableCommits + samplingRecords(meta, diagnostics)
                            val pendingDrafts = drafts.takeIf { it.isNotEmpty() }
                            val hasSealableOutput = pendingDrafts != null ||
                                batch.any { it.commitType !in CommitType.NonMainTrackCommitTypes }
                            state.submitted = true
                            var recoveredFromLostReceipt = false
                            val committedIndex = try {
                                host.commitModelResponse(state.frontier, batch, pendingDrafts, replayThrough = headIndex)
                            } catch (failure: Exception) {
                                if (failure.isProviderWriteOwnershipLost() || failure is MainTrackFrontierMismatchException) throw failure
                                val recovered = try {
                                    storage.successAfter(state.frontier, headIndex, state.logicalId, "Success")
                                        ?: error("No matching durable response receipt is visible.")
                                } catch (readFailure: Exception) {
                                    if (readFailure.isProviderWriteOwnershipLost()) throw readFailure
                                    failure.addSuppressed(readFailure)
                                    // Recovery resolves the durable window before deciding whether to resample.
                                    throw RecoverableTurnInterruptionException(
                                        "Responses request ${state.logicalId} completed remotely but its local commit could not be confirmed.",
                                        failure,
                                    )
                                }
                                recoveredFromLostReceipt = true
                                host.settleRecoveredModelResponse(state.frontier, recovered, hasSealableOutput)
                                host.confirmModelResponse(state.frontier, recovered, pendingDrafts)
                                recovered
                            }
                            if (!recoveredFromLostReceipt) {
                                val committedMain = if (hasSealableOutput) committedIndex else state.frontier.mainTrackIndex
                                val actual = host.currentFrontier()
                                if (actual != state.frontier.copy(mainTrackIndex = committedMain)) {
                                    throw MainTrackFrontierMismatchException(state.frontier.turnClock, committedMain, actual)
                                }
                            }
                            if (hasRemoteWorkspace && meta?.totalTokens != null) {
                                usageCommit = ResponsesTurnUsageCommit(
                                    commitIndex = committedIndex,
                                    revertClock = state.frontier.revertClock.value,
                                    instructions = request.instructions,
                                )
                            }
                            pendingDrafts != null
                        } catch (failure: Throwable) {
                            if (!tokenSettled) {
                                finishTurnSessionWithoutBaseline(turnSession, result.requestToken)
                            }
                            throw failure
                        }
                        result.requestToken?.let {
                            turnSession?.confirmRequest(
                                it, state.frontier, result.stagedCandidate, result.confirmedTurnState,
                            )
                            activeWsBaselineScope = result.stagedCandidate?.let { candidate ->
                                candidate.scopeIdentity to candidate.connectionGeneration
                            }
                        }
                        confirmedUsage = usageCommit?.let { scopeIdentity to it }
                        if (result.response.endTurn == false || hasPendingTools) {
                            RequestFinish.Continue
                        } else {
                            RequestFinish.Finish
                        }
                    }
                } }
            } catch (failure: ResponsesAttemptFailure) {
                fun yieldFailure(reason: SamplingYieldReason, delay: Long? = null): SamplingOutcome {
                    val outcome = yieldOutcome(reason, delay)
                    runCatching { state.exitEvidence.yielded(step, state.trace, failure, reason, delay) }
                    return outcome
                }
                fun terminate(error: Throwable): Nothing {
                    runCatching { state.exitEvidence.ending(step, state.trace, failure, error, slots, request) }
                    throw error
                }
                if (failure.emittedVisibleOutput) {
                    state.emittedVisibleOutput = true
                }
                if (!failure.rejected) {
                    state.logicalIdHasUnknown = true
                    if (state.logicalIdHasUnprovenDispatch) {
                        state.logicalIdHasUnprovenUnknown = true
                    }
                }
                if (!failure.rejected && !failure.retryable) {
                    val exception = failure.exception
                    val wrapWithDiagnostic = exception == null ||
                        (exception is OpenAiResponseStreamIncompleteException && failure.diagnostic != null) ||
                        (exception is OpenAiFailureDiagnosticCarrier && exception.failureDiagnostic == null && failure.diagnostic != null)
                    if (wrapWithDiagnostic) terminate(failure)
                    throw exception
                }
                val priorAllBranchProven = !state.logicalIdHasUnprovenDispatch &&
                    state.evidence?.hasUnprovenDispatch != true
                val noUnknownOutcome = !state.logicalIdHasUnknown &&
                    state.evidence?.unconfirmed.isNullOrEmpty() &&
                    state.evidence?.hasUnprovenDispatch != true
                val canResample = !state.emittedVisibleOutput &&
                    !failure.emittedVisibleOutput &&
                    !failure.diagnostic.blocksSpecialRecovery() &&
                    (priorAllBranchProven || (failure.rejected && noUnknownOutcome))
                if (failure.rejected) {
                    state.lastAttemptRejected = true
                    val cipherRejected = failure.sentPrivate && failure.isInvalidEncryptedContentFailure()
                    val revoked = if (cipherRejected) {
                        try {
                            revokeSentPrivateContent()
                        } catch (error: Exception) {
                            error.addSuppressed(failure)
                            throw error
                        }
                    } else false
                    if (!state.logicalIdHasUnknown) {
                        host.commit(
                            state.frontier,
                            listOf(state.standalone(state.observations("Rejected", failure.diagnostic?.reason?.name, includeAttempts = false))),
                            replayThrough = storage.contentHeadAt(state.frontier),
                        )
                    }
                    if (failure.diagnostic?.reason == OpenAiFailureReason.ContextLengthExceeded &&
                        !failure.diagnostic.blocksSpecialRecovery()
                    ) {
                        val costs = state.budget.rejectedCosts
                        costs[binding.costDomain] = minOf(costs[binding.costDomain] ?: Long.MAX_VALUE, requestCost)
                        if (recoverFromContextLengthExceeded()) {
                            return yieldFailure(SamplingYieldReason.WindowMaintenance)
                        }
                    }
                    if (cipherRejected) {
                        if (revoked && canResample && !state.budget.cipherRecoveryAttempted && state.retries <= MAX_RETRIES) {
                            state.budget.cipherRecoveryAttempted = true
                            return yieldFailure(SamplingYieldReason.ProtocolRecovery)
                        }
                        terminate(failure)
                    }
                }
                val missingContinuation = canResample &&
                    failure.rejected &&
                    failure.diagnostic.isExplicitMissingContinuationRejection()
                if (missingContinuation &&
                    (failure.usedWebSocketContinuation || failure.usedTurnState) &&
                    !state.recoveredMissingWsContinuation &&
                    state.retries <= MAX_RETRIES
                ) {
                    // An explicit rejection permits one replay without the old in-memory ID or routing state.
                    state.recoveredMissingWsContinuation = true
                    // Only a rejected turn state may also be bound to the connection by the handshake.
                    if (failure.diagnostic.isInvalidTurnState()) resetTurnSession()
                    return yieldFailure(SamplingYieldReason.ProtocolRecovery)
                }
                val retry = if (canResample) {
                    failure.nextRetry(
                        previous = attemptRetries,
                        recoveryScope = responsesRetryScope(state.logicalId),
                    )
                } else {
                    null
                }
                if (retry != null) {
                    host.commit(state.frontier, listOf(retry), replayThrough = headIndex)
                    return yieldFailure(SamplingYieldReason.RetryBackoff, failure.delayMillis(retry, clock))
                }
                if (canResample && failure.retryable) terminate(ResponsesRetriesExhausted(attemptRetries, failure))
                terminate(failure)
            }
            return SamplingOutcome.Finished(ModelResponse(finish, null))
        } catch (failure: ProviderUnavailableException) {
            currentCoroutineContext().ensureActive()
            val frozen = expectedFrontier
            if (frozen != null) {
                val actual = host.currentFrontier()
                if (actual.revertClock != frozen.revertClock) {
                    val mismatch = RevertClockMismatchException(frozen.revertClock, actual.revertClock)
                    state.exitFailure = mismatch
                    throw mismatch
                }
                if (actual != frozen) {
                    val mismatch = MainTrackFrontierMismatchException(frozen.turnClock, frozen.mainTrackIndex, actual)
                    state.exitFailure = mismatch
                    throw mismatch
                }
            }
            val unconfirmed = buildList {
                addAll(state.evidence?.unconfirmed.orEmpty())
                if (state.logicalIdHasUnknown && state.logicalId !in this) add(state.logicalId)
            }
            val toThrow = if (unconfirmed.isEmpty()) {
                failure
            } else {
                val action = if (state.sentAnyAttempt) "Recovery attempted; no further request sent." else "No retry sent this time."
                ProviderUnavailableException(
                    failure.providerId,
                    "Responses request(s) ${unconfirmed.joinToString()}: remote outcome unknown. $action " +
                        "${failure.message} Verify the remote outcome before explicitly resuming or choosing another model.",
                )
            }
            state.exitFailure = toThrow
            throw toThrow
        } catch (_: SamplingPreemptedCancellation) {
            currentCoroutineContext().ensureActive()
            host.requireActiveTurn()
            return preemptedOutcome()
        } catch (failure: Throwable) {
            state.exitFailure = failure
            throw failure
        } finally {
            if (!yielding) {
                finalizeUnfinishedObservation(host, state, state.exitFailure)
            }
        }
    }

    private fun ProviderExecutionTarget.turnScopeIdentity(
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        config: LlmConfig.Responses,
    ): ResponsesTurnScopeIdentity =
        ResponsesTurnScopeIdentity(
            endpoint = target.baseUrl.trim().trimEnd('/'),
            providerId = config.providerId,
            accountId = target.chatGptAccountId?.takeIf(String::isNotBlank),
            protocol = protocol,
            windowId = settings.windowId,
            cwd = settings.cwd,
            revertClock = frontier.revertClock.value,
            turnClock = frontier.turnClock.value,
            credentialDigest = java.util.HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(target.bearerToken.toByteArray()),
            ),
            turnId = settings.turnId,
            model = config.model.value,
            catalogIdentity = catalogIdentity?.let(::CatalogIdentityKey),
            privateBindingGeneration = privateBindingGeneration,
        )

    private suspend fun sample(
        sink: ProviderStreamSink,
        host: ModelRequest,
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        runner: AgentRunnerSettings.Responses,
        config: LlmConfig.Responses,
        executionTarget: ProviderExecutionTarget,
        scopeIdentity: ResponsesTurnScopeIdentity,
        request: ResponsesRequestInput,
        turnSession: ResponsesTurnSession?,
        beforeCreateResponse: suspend (Boolean) -> Unit,
        beforeSend: suspend () -> Unit,
        onSent: () -> Unit,
        onZeroSentRejected: () -> Unit,
    ): CompletedAttempt {
        val mapper = ResponsesStreamEventMapper()
        val outputEstimate = ResponseOutputEstimate()
        val routing = settings.toResponsesMetadata(CodexResponsesRequestKind.Turn, host.storage.fallbackThreadId(settings))
        val target = executionTarget.target
        val protocol = executionTarget.protocol
        val requestToken = turnSession?.beginRequest(scopeIdentity)
        if (activeWsBaselineScope?.first != scopeIdentity) {
            activeWsBaselineScope = null
        }
        val requestTurnState = requestToken?.let { turnSession.turnStateFor(it) }
            .takeIf { protocol == OpenAiResponsesProtocol.ChatGptOAuth }
        val wsSession = turnSession?.openOrBorrowTransportSession(protocol = protocol)
        val mayUseStatefulWsContinuation = wsSession != null &&
            requestToken != null &&
            !wsSession.isWebSocketDisabledForTurn &&
            wsSession.isConnectionOpen &&
            activeWsBaselineScope == (scopeIdentity to wsSession.currentConnectionGeneration)
        val branchProven = request.tools.all(ToolSpec::isLocalToolProposalOnly) &&
            !mayUseStatefulWsContinuation
        var lastWireSelection: OpenAiResponsesWireSelection? = null
        var lastDispatch: OpenAiResponsesDispatch? = null
        var headers: OpenAiResponseHeaders? = null
        var diagnostic: OpenAiFailureDiagnostic? = null
        var observedResponseId: String? = null
        val evidence = ResponsesAttemptEvidence()

        fun exitFacts(details: OpenAiFailureDiagnostic?, httpError: Boolean = false): ResponsesExitFacts? =
            runCatching {
                responsesExitFacts(
                    evidence, details, httpError, wsSession != null && requestToken != null,
                    lastDispatch, lastWireSelection, request.input.size,
                )
            }.getOrNull()

        val observeHeaders: suspend (OpenAiResponseHeaders) -> Unit = { headers = it }

        fun usedWebSocketContinuation(): Boolean =
            lastDispatch?.let { it.transport == OpenAiResponsesTransport.WebSocketV2 && it.usedPreviousResponseId } == true

        fun OpenAiFailureDiagnostic.withAttemptMetadata(eventResponseId: String? = null) = copy(
            httpStatus = httpStatus ?: headers?.httpStatus,
            requestId = requestId?.takeIf(String::isNotBlank) ?: headers?.requestId?.takeIf(String::isNotBlank),
            responseId = responseId?.takeIf(String::isNotBlank)
                ?: eventResponseId?.takeIf(String::isNotBlank)
                ?: observedResponseId,
        )

        var beforeSendRejected = false
        var passedBeforeSend = false
        fun sentPrivate(): Boolean {
            if (!passedBeforeSend || beforeSendRejected || evidence.conflict) return false
            if (wsSession == null || requestToken == null) return request.input.containsPrivateInput()
            return lastDispatch?.sentPrivateInput(lastWireSelection) == true
        }
        val guardedBeforeSend: suspend () -> Unit = {
            beforeSendRejected = false
            try {
                beforeSend()
            } catch (rejected: Throwable) {
                beforeSendRejected = true
                throw rejected
            }
            passedBeforeSend = true
        }

        try {
            beforeCreateResponse(branchProven)
            val stream = if (wsSession != null && requestToken != null) {
                wsSession.createResponse(
                    model = config.model,
                    input = request.input,
                    instructions = request.instructions,
                    store = false,
                    previousResponseId = null,
                    tools = request.tools,
                    toolChoice = runner.toolChoice,
                    parallelToolCalls = runner.parallelToolCalls,
                    reasoning = runner.reasoning.copy(effort = config.effort),
                    include = runner.include,
                    serviceTier = (config as? LlmConfig.Codex)?.tier,
                    promptCacheKey = runner.promptCacheKey ?: routing.threadId,
                    text = runner.text,
                    installationId = runner.installationId,
                    sessionId = runner.sessionId,
                    threadId = routing.threadId,
                    turnId = routing.turnId,
                    windowId = routing.windowId,
                    threadSource = "user",
                    turnTrigger = "user",
                    turnState = requestTurnState,
                    onResponseHeaders = observeHeaders,
                    target = target,
                    protocol = protocol,
                    selectWireRequest = { wsContext ->
                        val selected = if (branchProven) {
                            OpenAiResponsesWireSelection.Full
                        } else {
                            turnSession.selectWireRequest(requestToken, scopeIdentity, wsContext)
                        }
                        selected.also { lastWireSelection = it }
                    },
                    onDispatch = { dispatch ->
                        lastDispatch = dispatch
                    },
                    beforeSend = guardedBeforeSend,
                )
            } else {
                client.createResponse(
                    model = config.model,
                    input = request.input,
                    instructions = request.instructions,
                    store = false,
                    previousResponseId = null,
                    tools = request.tools,
                    toolChoice = runner.toolChoice,
                    parallelToolCalls = runner.parallelToolCalls,
                    reasoning = runner.reasoning.copy(effort = config.effort),
                    include = runner.include,
                    serviceTier = (config as? LlmConfig.Codex)?.tier,
                    promptCacheKey = runner.promptCacheKey ?: routing.threadId,
                    text = runner.text,
                    installationId = runner.installationId,
                    sessionId = runner.sessionId,
                    threadId = routing.threadId,
                    turnId = routing.turnId,
                    windowId = routing.windowId,
                    threadSource = "user",
                    turnTrigger = "user",
                    turnState = requestTurnState,
                    onResponseHeaders = observeHeaders,
                    target = target,
                    beforeSend = guardedBeforeSend,
                )
            }
            stream.collectResponseEvents(
                protocol, isWebSocket = { lastDispatch?.transport == OpenAiResponsesTransport.WebSocketV2 },
            ) { observed ->
                val event = observed.event
                val eventResponseId = when (event) {
                    is ResponsesStreamEvent.Metadata -> event.responseId
                    is ResponsesStreamEvent.Created -> event.response.id
                    is ResponsesStreamEvent.InProgress -> event.response.id
                    is ResponsesStreamEvent.Completed -> event.response.id
                    is ResponsesStreamEvent.Failed -> event.response.id
                    is ResponsesStreamEvent.Incomplete -> event.response.id
                    is ResponsesStreamEvent.Error -> event.responseId
                    else -> null
                }?.takeIf(String::isNotBlank)
                if (eventResponseId != null) observedResponseId = eventResponseId
                event.explicitModerationReason()?.let { reason ->
                    val details = event.toFailureDiagnostic()?.withAttemptMetadata(eventResponseId)
                    throw OpenAiModerationBlockedException(
                        reason = reason,
                        httpStatus = details?.httpStatus ?: headers?.httpStatus,
                        requestId = details?.requestId?.takeIf(String::isNotBlank) ?: headers?.requestId?.takeIf(String::isNotBlank),
                        responseId = details?.responseId?.takeIf(String::isNotBlank) ?: observedResponseId,
                        diagnostic = details,
                    )
                }
                val eventDiagnostic = when (event) {
                    is ResponsesStreamEvent.Completed -> null // Evaluate the retained terminal at settlement.
                    is ResponsesStreamEvent.Error,
                    is ResponsesStreamEvent.Other -> if (evidence.terminal == null) event.toFailureDiagnostic() else null
                    else -> event.toFailureDiagnostic()
                }
                eventDiagnostic?.let { diagnostic = it.withAttemptMetadata() }
                for (mapped in mapper.map(event)) {
                    evidence.observe(mapped)
                    sink.emit(mapped)
                }
                outputEstimate.observe(event)
                if (evidence.observe(observed, lastDispatch?.transport == OpenAiResponsesTransport.WebSocketV2)) {
                    resetTurnSession()
                }
            }
            onSent()
        } catch (failure: CancellationException) {
            finishTurnSessionWithoutBaseline(turnSession, requestToken)
            if (beforeSendRejected) onZeroSentRejected() else if (passedBeforeSend) onSent()
            throw failure
        } catch (failure: Exception) {
            if (failure is ProviderUnavailableException ||
                failure is MainTrackFrontierMismatchException ||
                failure is RevertClockMismatchException ||
                failure.isProviderWriteOwnershipLost()
            ) {
                finishTurnSessionWithoutBaseline(turnSession, requestToken)
                if (beforeSendRejected) onZeroSentRejected() else if (passedBeforeSend) onSent()
                throw failure
            }
            if (passedBeforeSend && !beforeSendRejected) onSent()
            val details = (failure as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic ?: diagnostic.takeIf { evidence.terminal == null }
            val retryAfterFromFailure = (failure as? OpenAiRetryableStreamException)?.retryAfter
                ?: (failure as? OpenAiHttpStreamException)?.retryAfter ?: headers?.retryAfter
            val usedWs = usedWebSocketContinuation()
            if (failure is OpenAiRetryableStreamException && lastDispatch?.transport == OpenAiResponsesTransport.WebSocketV2) {
                resetTurnSession()
            } else {
                finishTurnSessionWithoutBaseline(turnSession, requestToken)
            }
            throw ResponsesAttemptFailure(
                diagnostic = details,
                exitFacts = exitFacts(details, failure is OpenAiHttpStreamException),
                exception = failure,
                allowUnmappedRetry = failure is OpenAiRetryableStreamException,
                mayResample = evidence.terminal == null && failure is OpenAiRetryableStreamException,
                retryAfter = retryAfterFromFailure,
                usedWebSocketContinuation = usedWs,
                usedTurnState = requestTurnState != null,
                emittedVisibleOutput = evidence.visible,
                sentPrivate = sentPrivate(),
            )
        }
        if (evidence.conflict) {
            finishTurnSessionWithoutBaseline(turnSession, requestToken)
            error("Duplicate or conflicting Responses WebSocket terminal events.")
        }
        val finished = evidence.terminal
        val completionFailure = (finished?.event as? ResponsesStreamEvent.Completed)?.toFailureDiagnostic()
        return when (val event = finished?.event) {
            is ResponsesStreamEvent.Completed if completionFailure == null -> {
                if (mapper.hasOpenItems()) {
                    try {
                        sink.emit(AgentStreamEvent.PartEnded)
                    } catch (failure: CancellationException) {
                        finishTurnSessionWithoutBaseline(turnSession, requestToken)
                        throw failure
                    } catch (failure: Exception) {
                        if (failure.isProviderWriteOwnershipLost() || failure is MainTrackFrontierMismatchException) {
                            finishTurnSessionWithoutBaseline(turnSession, requestToken)
                            throw failure
                        }
                        ResponsesStreamLogger.warn(failure) {
                            "Failed to emit trailing PartEnded after completed Responses attempt."
                        }
                    }
                }
                val history = event.response.output.filterIsInstance<ResponseItem.HistoryItem>()
                val dispatch = lastDispatch
                val connectionGeneration = dispatch?.connectionGeneration
                val stagedCandidate = if (
                    turnSession != null &&
                    requestToken != null &&
                    dispatch != null &&
                    dispatch.transport == OpenAiResponsesTransport.WebSocketV2 &&
                    connectionGeneration != null &&
                    event.response.id.isNotBlank() &&
                    finished.outputAligned && history.size == event.response.output.size &&
                    history.canReplayWebSocketBaseline()
                ) {
                    val candidate = ResponsesTurnCandidate(
                        scopeIdentity = scopeIdentity,
                        connectionGeneration = connectionGeneration,
                        requestToken = requestToken,
                        expectedFrontier = frontier,
                        fullRequest = dispatch.fullRequest,
                        responseId = event.response.id,
                        outputItems = history,
                    )
                    if (turnSession.stageCandidate(candidate)) candidate else null
                } else null
                CompletedAttempt(
                    response = event.response,
                    items = history,
                    observed = finished.completion,
                    estimatedTokens = outputEstimate.estimatedTokens(event.response),
                    headers = headers,
                    requestTurnState = requestTurnState,
                    windowId = routing.windowId,
                    requestToken = requestToken,
                    confirmedTurnState = if (protocol == OpenAiResponsesProtocol.ChatGptOAuth) {
                        headers?.turnState?.takeIf { it.isNotBlank() } ?: requestTurnState
                    } else null,
                    stagedCandidate = stagedCandidate,
                )
            }
            is ResponsesStreamEvent.Incomplete -> {
                finishTurnSessionWithoutBaseline(turnSession, requestToken)
                throw ResponsesAttemptFailure(
                    diagnostic = diagnostic,
                    exception = OpenAiResponseStreamIncompleteException(event.response.incompleteDetails),
                    usedWebSocketContinuation = usedWebSocketContinuation(),
                    usedTurnState = requestTurnState != null,
                    emittedVisibleOutput = evidence.visible,
                )
            }
            else -> {
                val failureDiagnostic = completionFailure?.withAttemptMetadata() ?: diagnostic
                val usedWs = usedWebSocketContinuation()
                if (completionFailure?.termination == OpenAiFailureTermination.StreamError &&
                    lastDispatch?.transport == OpenAiResponsesTransport.WebSocketV2
                ) {
                    resetTurnSession()
                } else {
                    finishTurnSessionWithoutBaseline(turnSession, requestToken)
                }
                val allowUnmappedRetry = when (event) {
                    is ResponsesStreamEvent.Failed -> true
                    is ResponsesStreamEvent.Error -> diagnostic?.termination != OpenAiFailureTermination.HttpError
                    null -> diagnostic == null ||
                        diagnostic?.termination == OpenAiFailureTermination.MissingTerminal ||
                        diagnostic?.termination == OpenAiFailureTermination.ResponseFailed
                    else -> false
                }
                throw ResponsesAttemptFailure(
                    diagnostic = failureDiagnostic,
                    exitFacts = exitFacts(failureDiagnostic),
                    allowUnmappedRetry = allowUnmappedRetry,
                    mayResample = completionFailure == null || completionFailure.termination == OpenAiFailureTermination.ResponseFailed,
                    retryAfter = headers?.retryAfter,
                    usedWebSocketContinuation = usedWs,
                    usedTurnState = requestTurnState != null,
                    emittedVisibleOutput = evidence.visible,
                    sentPrivate = sentPrivate(),
                )
            }
        }
    }

    override suspend fun compact(
        host: ModelRequest,
        prefix: AgentContextPrefixSource,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Long {
        resetTurnSession()
        val frontier = host.captureFrontier()
        val storage = host.storage
        val settingsEntry = storage.responsesSettingsEntry(frontier)
        val settings = settingsEntry.commit as KodexAgentSettings
        return observeTurnWork {
            val headIndex = storage.contentHeadAt(frontier)
            val modelWindow = storage.modelWindowAt(
                TimelineHead(frontier.revertClock, headIndex),
                ResponsesWindowTypes,
            )
            val originalRequiresImage = modelWindow.checkpoint?.commit?.containsImageInput() == true ||
                modelWindow.suffix.containsImageRowInput()
            val binding = resolveResponsesBinding(
                settings,
                providerResolver?.invoke(settings.responsesRunner().providerConfig.providerId),
                requireImage = false,
                entry = BindingEntry.Compact,
            )
            val renderedPrefix = prefix.resolve(settings).renderBuiltIn()
            revalidate(settings, binding, BindingEntry.ManualCheck, requireImage = false)
            var refusal: HandoffRefusal? = null
            compactAt(
                host = host,
                frontier = frontier,
                settingsEntry = settingsEntry,
                settings = settings,
                binding = binding,
                revalidate = { currentSettings, requireImage ->
                    revalidate(currentSettings, binding, BindingEntry.ManualCheck, requireImage = requireImage)
                },
                trigger = trigger,
                reason = reason,
                phase = phase,
                renderedPrefix = renderedPrefix,
                cause = if (trigger == CompactionTrigger.Manual) HandoffCause.Manual else HandoffCause.Soft,
                fallback = LocalCompactionFallback(),
                initialRequiresImage = originalRequiresImage,
                frozenHeadIndex = headIndex,
                frozenWindow = modelWindow,
                onRefused = { refusal = it },
            ) ?: throw IllegalStateException(
                refusal?.message ?: "Compaction did not produce a usable window.",
                refusal?.cause,
            )
        }
    }

    override suspend fun compactManual(
        host: ModelRequest,
        prefix: AgentContextPrefixSource,
    ): ManualCompactionStepResult {
        resetTurnSession()
        val frontier = host.captureFrontier()
        val storage = host.storage
        val settingsEntry = storage.responsesSettingsEntry(frontier)
        val settings = settingsEntry.commit as KodexAgentSettings
        val runner = settings.responsesRunner()
        fun sanitizeReason(raw: String?): String =
            raw?.replace("\u0000", "")?.trim()?.takeIf { it.isNotEmpty() } ?: "no_safe_improvement"
        return observeTurnWork {
            val headIndex = storage.contentHeadAt(frontier)
            if (headIndex <= 0L) {
                return@observeTurnWork ManualCompactionStepResult.Unchanged("empty_history")
            }
            val modelWindow = storage.modelWindowAt(
                TimelineHead(frontier.revertClock, headIndex),
                ResponsesWindowTypes,
            )
            val pendingByFinalGroup = storage.resolvePendingEmptyByGroup(modelWindow, frontier.revertClock)
            if (modelWindow.checkpoint == null &&
                modelWindow.responsesSlots(
                    settled = host.settledPendingCommits,
                    branch = storage.agentId?.let { AcpBranchIdentity(it, frontier.revertClock) },
                    pendingEmptyAtGroup = { groupIndex -> pendingByFinalGroup[groupIndex] == true },
                ).work.isEmpty()
            ) {
                return@observeTurnWork ManualCompactionStepResult.Unchanged("empty_history")
            }
            val originalRequiresImage = modelWindow.checkpoint?.commit?.containsImageInput() == true ||
                modelWindow.suffix.containsImageRowInput()
            val binding = try {
                resolveResponsesBinding(
                    settings,
                    providerResolver?.invoke(runner.providerConfig.providerId),
                    requireImage = false,
                    entry = null,
                )
            } catch (_: ProviderUnavailableException) {
                null
            }
            val offlineConfig = (runner.providerConfig as? Recorded.Current)?.value
            val offlineProtocol = when (offlineConfig) {
                is LlmConfig.Codex -> OpenAiResponsesProtocol.CodexApi
                is LlmConfig.DeepSeek -> OpenAiResponsesProtocol.DeepSeekResponses
                null -> null
            }
            val renderedPrefix = try {
                prefix.resolve(settings).renderBuiltIn()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure.isNonSwallowableCompactionControlFailure()) throw failure
                failure.cause?.let { if (it.isNonSwallowableCompactionControlFailure()) throw it }
                ""
            }
            suspend fun runLocalHandoff(
                config: LlmConfig.Responses?,
                protocol: OpenAiResponsesProtocol?,
                limit: Long?,
                capacity: Long?,
                allowImages: Boolean,
                privateBindingGeneration: String?,
                beforeCommit: suspend (Boolean) -> Unit,
            ): ManualCompactionStepResult {
                if (config == null || protocol == null) {
                    return ManualCompactionStepResult.Unchanged("provider_unavailable")
                }
                if (!protocol.policy.supports(runner, toolSpecs)) {
                    return ManualCompactionStepResult.Unchanged("unsupported_options_or_tools")
                }
                var refusal: HandoffRefusal? = null
                val committed = try {
                    host.replaceResponsesWindow(
                        frontier = frontier,
                        settings = settings,
                        config = config,
                        protocol = protocol,
                        prefix = renderedPrefix,
                        tools = toolSpecs,
                        limit = limit,
                        cause = HandoffCause.Manual,
                        automatic = false,
                        writes = 0,
                        capacity = capacity,
                        beforeCommit = beforeCommit,
                        allowImages = allowImages,
                        privateBindingGeneration = privateBindingGeneration,
                        onRefused = { refusal = it },
                    )
                } catch (unavailable: ProviderUnavailableException) {
                    if (host.checkpointCommitEntered) throw unavailable
                    return ManualCompactionStepResult.Unchanged("binding_changed")
                } catch (failure: ReplayProjectionFailure) {
                    if (host.checkpointCommitEntered) throw failure
                    return ManualCompactionStepResult.Unchanged(sanitizeReason(failure.message))
                }
                return if (committed != null) {
                    ManualCompactionStepResult.Compacted(committed)
                } else {
                    ManualCompactionStepResult.Unchanged(sanitizeReason(refusal?.message))
                }
            }

            suspend fun runOfflineLocalHandoff(): ManualCompactionStepResult = runLocalHandoff(
                config = offlineConfig,
                protocol = offlineProtocol,
                limit = null,
                capacity = null,
                allowImages = true,
                privateBindingGeneration = null,
                beforeCommit = {},
            )

            if (binding == null) {
                return@observeTurnWork runOfflineLocalHandoff()
            }
            if (binding.compactionMode == ResponsesCompactionMode.Disabled || host.interruptedPending) {
                return@observeTurnWork runLocalHandoff(
                    config = binding.config,
                    protocol = binding.protocol,
                    limit = binding.threshold,
                    capacity = binding.effectiveWindow,
                    allowImages = binding.supportsImage,
                    privateBindingGeneration = binding.executionTarget.privateBindingGeneration,
                    beforeCommit = { writeRequiresImage ->
                        revalidate(settings, binding, BindingEntry.ManualCheck, requireImage = writeRequiresImage)
                    },
                )
            }
            var refusal: HandoffRefusal? = null
            var nonCheckpointWriteAttempted = false
            val committed = try {
                revalidate(settings, binding, BindingEntry.ManualCheck, requireImage = false)
                compactAt(
                    host = host,
                    frontier = frontier,
                    settingsEntry = settingsEntry,
                    settings = settings,
                    binding = binding,
                    revalidate = { currentSettings, requireImage ->
                        revalidate(currentSettings, binding, BindingEntry.ManualCheck, requireImage = requireImage)
                    },
                    trigger = CompactionTrigger.Manual,
                    reason = CompactionReason.UserRequested,
                    phase = CompactionPhase.StandaloneTurn,
                    renderedPrefix = renderedPrefix,
                    cause = HandoffCause.Manual,
                    fallback = LocalCompactionFallback(),
                    initialRequiresImage = originalRequiresImage,
                    frozenHeadIndex = headIndex,
                    frozenWindow = modelWindow,
                    onBeforeNonCheckpointWrite = { nonCheckpointWriteAttempted = true },
                    onRefused = { refusal = it },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (interrupted: RecoverableTurnInterruptionException) {
                throw interrupted
            } catch (failure: Exception) {
                if (host.checkpointCommitEntered || nonCheckpointWriteAttempted) throw failure
                if (failure !is ProviderUnavailableException && failure.isNonSwallowableCompactionControlFailure()) {
                    throw failure
                }
                return@observeTurnWork if (failure is ProviderUnavailableException) {
                    ManualCompactionStepResult.Unchanged("binding_changed")
                } else {
                    runLocalHandoff(
                        config = binding.config,
                        protocol = binding.protocol,
                        limit = binding.threshold,
                        capacity = binding.effectiveWindow,
                        allowImages = binding.supportsImage,
                        privateBindingGeneration = binding.executionTarget.privateBindingGeneration,
                        beforeCommit = { writeRequiresImage ->
                            revalidate(settings, binding, BindingEntry.ManualCheck, requireImage = writeRequiresImage)
                        },
                    )
                }
            }
            if (committed != null) {
                ManualCompactionStepResult.Compacted(committed)
            } else {
                ManualCompactionStepResult.Unchanged(sanitizeReason(refusal?.message))
            }
        }
    }

    private suspend fun persistPrivateInvalidThrough(
        host: ModelRequest,
        initialFrontier: MainTrackFrontier,
        initialSettingsEntry: IndexedAgentCommit,
        initialSettings: KodexAgentSettings,
        targetThrough: HistoryPosition,
        beforeWrite: suspend () -> Unit,
    ): Pair<MainTrackFrontier, IndexedAgentCommit> {
        val storage = host.storage
        val frontier = initialFrontier
        val settingsEntry = initialSettingsEntry
        val settings = initialSettings
        while (true) {
            host.requireActiveTurn()
            val nextBound = maxHistoryPosition(settings.privateInvalidThrough, targetThrough)
            if (nextBound == settings.privateInvalidThrough) {
                return frontier to settingsEntry
            }
            val headIndex = storage.contentHeadAt(frontier)
            val updated = settings.copy(privateInvalidThrough = nextBound)
            beforeWrite()
            try {
                val committedIndex = host.commit(frontier, listOf(updated), replayThrough = headIndex)
                val committedFrontier = frontier.copy(mainTrackIndex = committedIndex)
                val actual = host.currentFrontier()
                if (actual != committedFrontier) {
                    throw MainTrackFrontierMismatchException(frontier.turnClock, committedIndex, actual)
                }
                val confirmedEntry = storage.responsesSettingsEntry(committedFrontier)
                check(confirmedEntry.commit == updated) {
                    "Cannot confirm persisted privateInvalidThrough snapshot."
                }
                return committedFrontier to confirmedEntry
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: MainTrackFrontierMismatchException) {
                if (failure.progressDrift &&
                    !failure.stopped &&
                    failure.expectedReplayThrough == headIndex &&
                    failure.actual == frontier &&
                    failure.actual.revertClock == frontier.revertClock &&
                    failure.actual.turnClock == frontier.turnClock &&
                    (failure.actualHeadIndex ?: 0L) > headIndex
                ) {
                    // Progress-only drift did not write; re-freeze and retry the single settings snapshot.
                    continue
                }
                throw failure
            } catch (failure: Exception) {
                if (failure.isNonSwallowableCompactionControlFailure()) throw failure
                val actual = host.currentFrontier()
                if (actual.revertClock != frontier.revertClock) {
                    throw RevertClockMismatchException(frontier.revertClock, actual.revertClock)
                }
                if (actual.turnClock != frontier.turnClock) throw failure
                if (actual.mainTrackIndex > frontier.mainTrackIndex) {
                    val group = storage.getCommitsIn(
                        actual.mainTrackIndex..actual.mainTrackIndex,
                        expectedRevertClock = frontier.revertClock,
                    ).singleOrNull()
                    if (actual.mainTrackIndex == headIndex + 1 && group != null && group.partIndex == 0 && group.commit == updated) {
                        return actual to group
                    }
                    throw MainTrackFrontierMismatchException(frontier.turnClock, frontier.mainTrackIndex, actual)
                }
                throw RecoverableTurnInterruptionException("Private authorization write outcome is unknown.", failure)
            }
        }
    }

    private suspend fun compactAt(
        host: ModelRequest,
        frontier: MainTrackFrontier,
        settingsEntry: IndexedAgentCommit,
        settings: KodexAgentSettings,
        binding: ResponsesBinding,
        revalidate: suspend (KodexAgentSettings, Boolean) -> Unit,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
        renderedPrefix: String,
        cause: HandoffCause,
        fallback: LocalCompactionFallback,
        handoffCapacity: Long? = binding.effectiveWindow,
        initialRequiresImage: Boolean = false,
        allowEncryptedCompactionSelfHeal: Boolean = true,
        onHealedEncryptedCompaction: () -> Unit = {},
        frozenHeadIndex: Long? = null,
        frozenWindow: ModelWindow? = null,
        onSettingsUpdated: (MainTrackFrontier, IndexedAgentCommit) -> Unit = { _, _ -> },
        onBeforeNonCheckpointWrite: () -> Unit = {},
        onRefused: ((HandoffRefusal) -> Unit)? = null,
    ): Long? {
        val storage = host.storage
        check(storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex).allowsCompactionPhase) {
            "Cannot compact empty history or history with pending tools."
        }
        val headIndex = frozenHeadIndex ?: storage.contentHeadAt(frontier)
        val modelWindow = frozenWindow ?: storage.modelWindowAt(
            TimelineHead(frontier.revertClock, headIndex),
            ResponsesWindowTypes,
        )
        val pendingByFinalGroup = storage.resolvePendingEmptyByGroup(modelWindow, frontier.revertClock)
        val evidence = modelWindow.responsesSlots(
            branch = storage.agentId?.let { AcpBranchIdentity(it, frontier.revertClock) },
            pendingEmptyAtGroup = { groupIndex -> pendingByFinalGroup[groupIndex] == true },
        )
        val originalRequiresImage = initialRequiresImage ||
            modelWindow.checkpoint?.commit?.containsImageInput() == true ||
            modelWindow.suffix.containsImageRowInput() ||
            evidence.containsImageInput()
        revalidate(settings, false)
        suspend fun handoff(
            handoffCause: HandoffCause,
            baseRequiresImage: Boolean,
            handoffFrontier: MainTrackFrontier = frontier,
            handoffSettings: KodexAgentSettings = settings,
        ): Long? {
            revalidate(handoffSettings, baseRequiresImage && binding.supportsImage)
            return fallback.historyHandoff {
                host.replaceResponsesWindow(
                    frontier = handoffFrontier,
                    settings = handoffSettings,
                    config = binding.config,
                    protocol = binding.protocol,
                    prefix = renderedPrefix,
                    tools = toolSpecs,
                    limit = binding.threshold,
                    cause = handoffCause,
                    automatic = trigger == CompactionTrigger.Auto,
                    writes = fallback.handoffWrites,
                    capacity = handoffCapacity,
                    beforeCommit = { writeRequiresImage ->
                        revalidate(handoffSettings, writeRequiresImage)
                    },
                    allowImages = binding.supportsImage,
                    privateBindingGeneration = binding.executionTarget.privateBindingGeneration,
                    onRefused = onRefused,
                )
            }
        }
        if (originalRequiresImage && !binding.supportsImage) return handoff(HandoffCause.Unreadable, false)
        return when (binding.compactionMode) {
            ResponsesCompactionMode.Disabled -> error("Context compaction is disabled for '${binding.providerId}'.")
            is ResponsesCompactionMode.LocalSummary -> handoff(cause, originalRequiresImage)
            ResponsesCompactionMode.RemoteV2 -> {
                check(binding.protocol.policy.nativeCompaction) {
                    "DeepSeek does not support native compaction."
                }
                val split = if (evidence.ambiguous) null else runCatching {
                    evidence.split(responsesToolRanges(evidence.work, null))
                }.getOrNull()
                val rawActiveSlots = if (split == null) emptyList() else {
                    evidence.work.subList(split.closed.size, evidence.work.size)
                }
                val canUseRemoteV2 = split != null &&
                    evidence.work.none { it.item is UnknownWork } &&
                    (split.closed.isNotEmpty() || evidence.history.isNotEmpty() ||
                        evidence.artifact is CompactionPoint.Native || evidence.artifact is CompactionPoint.Summary) &&
                    rawActiveSlots.none { it.item is UnknownWork || it.item is CompactionPoint }
                if (!canUseRemoteV2) {
                    return handoff(
                        if (evidence.ambiguous) HandoffCause.Unreadable else cause,
                        originalRequiresImage,
                    )
                }
                val rawPrefix = evidence.prefix(split)
                val retained = rawPrefix.retainedItems
                // RemoteV2 only receives safely separable closed history; active work stays local.
                val remoteEvidence = ResponsesEvidence(
                    history = evidence.history.filterNot { it is IndexEvent.NoSteer.ProgressNote },
                    artifact = evidence.artifact,
                    work = evidence.work.subList(0, split.closed.size)
                        .filterNot { it.item is IndexEvent.NoSteer.ProgressNote },
                    groups = emptyList(),
                    windowState = evidence.windowState,
                    ambiguous = false,
                )
                val compactRequiresImage = originalRequiresImage || remoteEvidence.containsImageInput()
                if (compactRequiresImage && !originalRequiresImage) {
                    revalidate(settings, true)
                }
                val replay = ResponsesWindow(
                    settings = settings,
                    config = binding.config,
                    protocol = binding.protocol,
                    prefix = renderedPrefix,
                    tools = toolSpecs,
                    agent = storage.agentId,
                    epoch = frontier.revertClock.value,
                    checkpointPosition = modelWindow.checkpoint?.position,
                    privateInvalidThrough = settings.privateInvalidThrough,
                    privateBindingGeneration = binding.executionTarget.privateBindingGeneration,
                )
                val activeItems = rawActiveSlots.map { slot ->
                    replay.sanitizeSlot(slot, evidence.windowState, settings.privateInvalidThrough).item
                }
                val projectedInput = try {
                    replay.project(remoteEvidence).input
                } catch (failure: ReplayProjectionFailure) {
                    if (failure.position < 0) throw failure
                    return handoff(HandoffCause.Unreadable, compactRequiresImage)
                }
                val remoteRequestRequiresImage = compactRequiresImage || projectedInput.containsImageResponseInput()
                if (remoteRequestRequiresImage && !compactRequiresImage) {
                    revalidate(settings, true)
                }
                val remotePrivateBinding = replay.currentPrivateBinding()
                    ?: return handoff(cause, originalRequiresImage)
                val originalCost = replay.project(evidence).cost(binding.protocol)
                if (projectedInput.isEmpty() || handoffCapacity != null && originalCost > handoffCapacity) {
                    return handoff(cause, originalRequiresImage)
                }
                val frozenThrough = if (headIndex > 0L) {
                    storage.getLastCommitsIn(
                        headIndex..headIndex,
                        limit = 1,
                        expectedRevertClock = frontier.revertClock,
                    ).lastOrNull()?.position
                } else {
                    null
                }
                val metadata = settings.toResponsesMetadata(
                    requestKind = CodexResponsesRequestKind.Compaction(CompactionTurnMetadata(
                        trigger, reason, CompactionImplementation.ResponsesCompactionV2, phase, CompactionStrategy.Memento,
                    )),
                    fallbackThreadId = storage.fallbackThreadId(settings),
                ).copy(threadSource = "user", turnTrigger = "user")
                val request = settings.toResponsesApiRequest(
                    binding.config,
                    projectedInput + ResponseItem.CompactionTrigger,
                    metadata.toCodexClientMetadata(),
                    toolSpecs,
                    previousResponseId = null,
                )
                val purpose = when {
                    trigger == CompactionTrigger.Manual -> RemoteCompactionPurpose.Manual
                    cause == HandoffCause.Rejected -> RemoteCompactionPurpose.AutoForced
                    else -> RemoteCompactionPurpose.AutoSoft
                }
                fun wrapRemoteCheckpoint(
                    native: CompactionPoint.Native,
                    trailingProgress: List<AgentCommit> = emptyList(),
                ): CompactionPoint {
                    val inner = native.copy(windowState = null)
                    val outerState = CompactionWindowState(
                        v = 1,
                        anchor = rawPrefix.anchor,
                        groups = split.groups,
                        privateBinding = remotePrivateBinding,
                        acp = null,
                    )
                    val point = CompactionPoint.Pruned(
                        items = listOf(inner) + activeItems + trailingProgress,
                        windowState = outerState,
                    )
                    val cost = replay.projectCandidate(point, checkNotNull(frozenThrough)).cost(binding.protocol)
                    if (handoffCapacity != null && cost >= handoffCapacity || cost >= originalCost) {
                        throw ReplayProjectionFailure(0, "Remote checkpoint does not reduce the full replay cost.")
                    }
                    return point
                }
                var sent: List<ResponseItem> = emptyList()
                host.commitRemoteResponsesWindow(
                    frontier = frontier,
                    settings = settings,
                    headIndex = headIndex,
                    sentInput = { sent },
                    compact = {
                        val result = client.createRemoteCompactionV2Response(
                            request,
                            binding.target,
                            purpose,
                            beforeSend = {
                                host.requireActiveTurn()
                                revalidate(settings, remoteRequestRequiresImage)
                                sent = projectedInput
                            },
                        )
                        CompactionPoint.Native(result.compactionOutput.id, result.compactionOutput.encryptedContent, retained)
                    },
                    recoverCipher = { invalidThrough, failure ->
                        resetTurnSession()
                        onBeforeNonCheckpointWrite()
                        val (nextFrontier, nextSettingsEntry) = persistPrivateInvalidThrough(
                            host = host,
                            initialFrontier = frontier,
                            initialSettingsEntry = settingsEntry,
                            initialSettings = settings,
                            targetThrough = invalidThrough,
                            beforeWrite = { revalidate(settings, false) },
                        )
                        onSettingsUpdated(nextFrontier, nextSettingsEntry)
                        if (!allowEncryptedCompactionSelfHeal) throw failure
                        onHealedEncryptedCompaction()
                        handoff(
                            HandoffCause.Cipher,
                            remoteRequestRequiresImage,
                            handoffFrontier = nextFrontier,
                            handoffSettings = nextSettingsEntry.commit as KodexAgentSettings,
                        )
                    },
                    beforeCommit = { writeRequiresImage ->
                        revalidate(settings, remoteRequestRequiresImage || writeRequiresImage)
                    },
                    through = frozenThrough,
                    wrapCheckpoint = { wrapRemoteCheckpoint(it) },
                    rebuild = { newHead, originalNative ->
                        val latestWindow = storage.modelWindowAt(
                            TimelineHead(frontier.revertClock, newHead),
                            setOf(CommitType.IndexEventNoSteer, CommitType.SnapshotAskUser, CommitType.CompactionPoint),
                        )
                        if ((latestWindow.checkpoint?.commitIndex ?: 0L) > headIndex) {
                            null
                        } else {
                            val delta = latestWindow.suffix
                                .dropWhile { it.commitIndex <= headIndex }
                                .map { it.commit }
                            if (delta.isEmpty() || delta.any { it !is IndexEvent.NoSteer.ProgressNote }) {
                                null
                            } else {
                                listOfNotNull(
                                    wrapRemoteCheckpoint(originalNative, delta),
                                    settings.nextContextWindow(),
                                )
                            }
                        }
                    },
                )
            }
        }
    }

    private suspend fun resolveInitialBinding(
        settings: KodexAgentSettings,
        requireImage: Boolean = false,
    ): ResponsesBinding {
        val config = (settings.runner as AgentRunnerSettings.Responses).providerConfig
        fun unavailable(detail: String): Nothing = throw ProviderUnavailableException(
            config.providerId,
            "Responses $detail. Refresh the catalog and explicitly resume, or choose another model.",
        )
        val current = providerResolver?.invoke(config.providerId)?.takeIf {
            it.providerId == config.providerId &&
                it.catalogIdentity != null &&
                it.protocol != OpenAiResponsesProtocol.Unknown
        } ?: unavailable("provider or catalog unavailable")
        tryResolveResponsesBinding(settings, current, requireImage = requireImage)?.let { return it }
        val await = current.awaitInitial
        val target = if (await != null) {
            await()?.takeIf {
                it.catalogIdentity === current.catalogIdentity &&
                    it.providerId == current.providerId &&
                    it.protocol == current.protocol &&
                    it.privateBindingGeneration == current.privateBindingGeneration &&
                    it.target == current.target
            } ?: unavailable("connection changed during initial catalog refresh")
        } else {
            current
        }
        return resolveResponsesBinding(settings, target, requireImage = requireImage, entry = BindingEntry.Initial)
    }

    private suspend fun revalidate(
        settings: KodexAgentSettings,
        expected: ResponsesBinding,
        entry: BindingEntry,
        requireImage: Boolean = false,
    ) {
        try {
            expected.requireSame(resolveResponsesBinding(
                settings,
                providerResolver?.invoke(expected.providerId),
                requireImage = requireImage,
                entry = entry,
            ))
        } catch (failure: ProviderUnavailableException) {
            resetTurnSession()
            throw failure
        }
    }
}

private val ResponsesCompactionLogger = KotlinLogging.logger {}
private val ResponsesStreamLogger = KotlinLogging.logger {}

internal const val MAX_RETRIES = SAMPLING_MAX_RECOVERY_RETRIES

private const val MAX_RETRY_DELAY_MS = 30_000L

private fun ToolSpec.isLocalToolProposalOnly(): Boolean = when (this) {
    is ResponsesApiTool -> true
    is FreeformTool -> true
    is ResponsesApiNamespace -> tools.all { tool ->
        when (tool) {
            is ResponsesApiTool -> true
        }
    }
}

internal fun pendingDispatch(
    id: String,
    provider: String,
    startedAt: String,
    durationNs: Long,
    reason: String? = null,
) = ResponsesRequestDiagnostics(id, provider, startedAt, durationNs, "DispatchPending", emptyList(), reason)

internal fun ResponsesAttemptFailure.nextRetry(
    previous: Int,
    recoveryScope: String? = null,
): StableRetry? =
    if (!emittedVisibleOutput && retryable && previous < MAX_RETRIES) {
        StableRetry(previous + 1, message, recoveryScope = recoveryScope)
    } else {
        null
    }

internal fun ResponsesAttemptFailure.delayMillis(retry: StableRetry, clock: Clock): Long =
    responsesRetryDelayMillis(retry.attempt, retryAfter, clock)

internal fun responsesRetryDelayMillis(
    retry: Int,
    retryAfter: OpenAiRetryAfter?,
    clock: Clock,
    random: Random = Random.Default,
): Long {
    val base = (1_000L shl (retry - 1)).coerceAtMost(MAX_RETRY_DELAY_MS)
    val serverDelay = when (retryAfter) {
        is OpenAiRetryAfter.Delay -> retryAfter.duration.inWholeMilliseconds
        is OpenAiRetryAfter.Until -> (retryAfter.instant - clock.now()).inWholeMilliseconds
        null -> 0L
    }
    return maxOf(random.nextLong(base * 9 / 10, base + base / 10 + 1), serverDelay)
        .coerceAtMost(MAX_RETRY_DELAY_MS)
}

private suspend fun ModelRequest.captureFrontier(): MainTrackFrontier {
    requireActiveTurn()
    return currentFrontier()
}

internal class ResponsesAttemptEvidence {
    var visible = false
        private set
    var terminal: ObservedResponseEvent? = null
        private set
    var conflict = false
        private set

    fun observe(mapped: AgentStreamEvent) {
        if (mapped !is AgentStreamEvent.UnknownItem && mapped !is AgentStreamEvent.ToolStatusChanged) visible = true
    }

    /** Returns whether the current connection must be reset. */
    fun observe(observed: ObservedResponseEvent, webSocket: Boolean): Boolean {
        val replace = when (observed.event) {
            is ResponsesStreamEvent.Failed, is ResponsesStreamEvent.Incomplete -> true
            is ResponsesStreamEvent.Completed, is ResponsesStreamEvent.Error -> false
            else -> {
                if (observed.event is ResponsesStreamEvent.OutputItemDone) visible = true
                return false
            }
        }
        val duplicate = terminal != null && webSocket
        if (duplicate) conflict = true
        if (terminal == null || replace) terminal = observed
        return duplicate
    }
}

internal class ResponsesAttemptFailure(
    val diagnostic: OpenAiFailureDiagnostic?,
    val exception: Exception? = null,
    allowUnmappedRetry: Boolean = false,
    mayResample: Boolean = false,
    val retryAfter: OpenAiRetryAfter? = null,
    val usedWebSocketContinuation: Boolean = false,
    val usedTurnState: Boolean = false,
    val emittedVisibleOutput: Boolean = false,
    val sentPrivate: Boolean = false,
    val exitFacts: ResponsesExitFacts? = null,
) : IllegalStateException(exception), OpenAiSelfFormattedFailure {
    var exitSummary: String? = null
    override val failureDiagnostic: OpenAiFailureDiagnostic? get() = diagnostic
    override val retries: Int? get() = (exception as? OpenAiFailureDiagnosticCarrier)?.retries
    override val operationId: Long? get() = (exception as? OpenAiFailureDiagnosticCarrier)?.operationId
    override val includesCauseSummary: Boolean get() = true
    val rejected = !emittedVisibleOutput && diagnostic != null &&
        exception !is OpenAiWebSocketUnknownOutcomeException &&
        exception !is OpenAiResponseStreamIncompleteException &&
        diagnostic.termination in setOf(
            OpenAiFailureTermination.HttpError, OpenAiFailureTermination.ResponseFailed, OpenAiFailureTermination.StreamError,
        ) && (diagnostic.termination != OpenAiFailureTermination.HttpError ||
            diagnostic.httpStatus?.let { it in 400..499 && it != 408 } == true)

    val retryable = !emittedVisibleOutput &&
        mayResample &&
        !diagnostic.isExplicitMissingContinuationRejection() &&
        when {
            diagnostic?.termination == OpenAiFailureTermination.HttpError ->
                diagnostic.isRetryableHttpFailure()
            else -> when (val reason = diagnostic?.reason) {
                null -> allowUnmappedRetry
                else -> reason.isRetryableProtocolReason()
            }
        }
    override val message: String
        get() = buildString {
            if (diagnostic != null) {
                append("Responses request failed: ")
                append(formatOpenAiFailureDiagnostic(diagnostic))
                when {
                    exception != null &&
                        exception !is OpenAiResponseStreamIncompleteException &&
                        exception !is OpenAiFailureDiagnosticCarrier ->
                        append(' ').append(openAiFailureSummary(exception, includeDiagnostics = false))
                    exception is OpenAiFailureDiagnosticCarrier &&
                        diagnostic.errorMessage.isNullOrBlank() &&
                        exception.cause != null ->
                        append(' ').append(openAiFailureSummary(exception.cause!!, includeDiagnostics = false))
                }
            } else {
                append("Responses request failed.")
                if (exception == null) {
                    append(" Stream ended without a terminal response event.")
                } else {
                    append(' ').append(openAiFailureSummary(exception))
                }
            }
        }
}

internal class ResponsesRetriesExhausted(
    override val retries: Int,
    val lastResponseFailure: ResponsesAttemptFailure,
) : IllegalStateException("Responses retries exhausted after $retries retries. ${lastResponseFailure.message}", lastResponseFailure),
    OpenAiSelfFormattedFailure {
    override val failureDiagnostic: OpenAiFailureDiagnostic? get() = lastResponseFailure.diagnostic
    override val operationId: Long? get() = lastResponseFailure.operationId
    override val includesCauseSummary: Boolean get() = true
}

internal fun OpenAiFailureDiagnostic?.blocksSpecialRecovery(): Boolean = this != null && (
    httpStatus in setOf(401, 403) ||
        reason == OpenAiFailureReason.InsufficientQuota ||
        reason == OpenAiFailureReason.SpendLimitExceeded
    )

private fun OpenAiFailureDiagnostic?.isInvalidTurnState(): Boolean =
    this != null && (errorCode == "invalid_turn_state" || errorType == "invalid_turn_state")

private fun OpenAiFailureDiagnostic?.isExplicitMissingContinuationRejection(): Boolean =
    this != null && isMissingContinuation() && httpStatus != 429 && httpStatus != 408 && httpStatus !in 500..599 &&
        reason != OpenAiFailureReason.InsufficientQuota && reason != OpenAiFailureReason.SpendLimitExceeded

private fun OpenAiFailureDiagnostic.isMissingContinuation(): Boolean =
    isInvalidTurnState() ||
        listOf(errorCode, errorType).any {
            it in setOf("previous_response_not_found", "invalid_previous_response_id", "response_not_found")
        } ||
        (errorParam == "previous_response_id" && httpStatus in setOf(400, 404)) ||
        isObservedCodelessInvalidPreviousResponseId()

internal fun List<ResponseItem>.containsPrivateInput(): Boolean = any {
    it is ResponseItem.Compaction || it is ResponseItem.Reasoning && !it.encryptedContent.isNullOrBlank()
}

internal fun OpenAiResponsesDispatch.sentPrivateInput(selection: OpenAiResponsesWireSelection?): Boolean =
    when {
        requestMode == OpenAiResponsesRequestMode.Incremental && usedPreviousResponseId &&
            transport == OpenAiResponsesTransport.WebSocketV2 ->
            (selection as? OpenAiResponsesWireSelection.Incremental)?.deltaInput?.containsPrivateInput() == true
        requestMode != OpenAiResponsesRequestMode.Full || usedPreviousResponseId -> false
        transport == OpenAiResponsesTransport.HttpSse || selection === OpenAiResponsesWireSelection.Full ->
            fullRequest.input.containsPrivateInput()
        else -> false
    }

internal fun Throwable.isInvalidEncryptedContentFailure(): Boolean {
    var rejected = false
    var current: Throwable? = this
    while (current != null) {
        if (current.isNonSwallowableCompactionControlFailure() || current is OpenAiWebSocketUnknownOutcomeException ||
            current is OpenAiResponseStreamIncompleteException || current is ResponsesAttemptFailure && !current.rejected
        ) return false
        val diagnostic = (current as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
        if (diagnostic != null) {
            if (diagnostic.blocksSpecialRecovery() || diagnostic.httpStatus in setOf(408, 409, 429) ||
                (diagnostic.httpStatus ?: 0) >= 500 ||
                diagnostic.termination !in setOf(
                    OpenAiFailureTermination.HttpError, OpenAiFailureTermination.StreamError, OpenAiFailureTermination.ResponseFailed,
                ) || (diagnostic.termination == OpenAiFailureTermination.HttpError && diagnostic.httpStatus !in 400..499) ||
                diagnostic.reason != null && diagnostic.reason != OpenAiFailureReason.InvalidEncryptedContent
            ) return false
            if (diagnostic.reason != OpenAiFailureReason.InvalidEncryptedContent &&
                diagnostic.errorCode != "invalid_encrypted_content" && diagnostic.errorType != "invalid_encrypted_content"
            ) return false
            rejected = true
        }
        current = current.cause?.takeIf { it !== current }
    }
    return rejected
}

internal fun KodexAgentStorage.fallbackThreadId(settings: KodexAgentSettings): String =
    agentId?.toString() ?: settings.windowId

private fun KodexAgentSettings.responsesRunner(): AgentRunnerSettings.Responses =
    requireNotNull(runner as? AgentRunnerSettings.Responses) { "Responses operations require a Responses runner." }

private suspend fun KodexAgentStorage.responsesSettingsEntry(frontier: MainTrackFrontier): IndexedAgentCommit {
    val entry = checkNotNull(
        getLastCommitsIn(
            1L..frontier.mainTrackIndex,
            setOf(CommitType.SnapshotLlmSettings),
            1,
            frontier.revertClock,
        ).lastOrNull(),
    ) { "Responses operations require initialized settings." }
    check(entry.commit is KodexAgentSettings) { "Responses operations require initialized settings." }
    return entry
}

private data class ResponsesTurnUsageCommit(
    val commitIndex: Long,
    val revertClock: Long,
    val instructions: String,
)

private data class EstimatedContextUsage(
    val totalTokens: Long,
    val baselineCommitIndex: Long,
)

/** The selected baseline already passed binding verification within the frozen window before this anchor check. */
private fun EstimatedContextUsage.matchesRemoteUsage(
    confirmed: ResponsesTurnUsageCommit?,
    revertClock: Long,
    instructions: String,
): Boolean = confirmed != null &&
    confirmed.commitIndex == baselineCommitIndex &&
    confirmed.revertClock == revertClock &&
    confirmed.instructions == instructions

/**
 * Estimates active context tokens strictly from the already-frozen [ModelWindow] snapshot,
 * starting from the last authoritative usage baseline after the checkpoint and adding
 * locally estimated tokens for state commits appended strictly after that baseline.
 */
private fun ModelWindow.estimatedContextTokens(
    frontier: MainTrackFrontier,
    headIndex: Long,
    settingsEntry: IndexedAgentCommit,
    settings: KodexAgentSettings,
    binding: ResponsesBinding,
    agentId: AgentId?,
): EstimatedContextUsage? {
    if (headIndex == 0L || suffix.isEmpty()) return null
    val metas = suffix.filter { it.commit is LlmRequestMeta }
    if (metas.isEmpty()) return null
    var pending: IndexedAgentCommit? = null

    fun consumeReversed(entries: List<IndexedAgentCommit>): IndexedAgentCommit? {
        for (i in entries.lastIndex downTo 0) {
            val entry = entries[i]
            val meta = entry.commit as LlmRequestMeta
            val total = meta.totalTokens
            if (pending != null) {
                val pendingTotal = (pending!!.commit as LlmRequestMeta).totalTokens
                val previousTotal = total ?: 0L
                if (pendingTotal != previousTotal) return pending
                pending = null
            }
            if (total == null) continue
            when (meta) {
                is LlmRequestMeta.Usage -> return entry
                is LlmRequestMeta.Response -> when {
                    meta.usage != null -> return entry
                    total > 0L -> pending = entry
                }
            }
        }
        return null
    }

    val resolved = consumeReversed(metas) ?: pending ?: return null
    val bindingMatches = if (resolved.commitIndex in settingsEntry.commitIndex..headIndex) {
        true
    } else {
        val active = suffix.lastOrNull {
            it.commit is KodexAgentSettings && it.commitIndex <= resolved.commitIndex
        }?.commit as? KodexAgentSettings
        val runner = active?.runner as? AgentRunnerSettings.Responses
        if (active == null || runner == null || active.cwd != settings.cwd) {
            false
        } else {
            when (val recorded = runner.providerConfig) {
                is Recorded.Current -> {
                    val value = recorded.value
                    value::class == binding.config::class &&
                        value.providerId == binding.config.providerId &&
                        value.model == binding.config.model
                }
                is Recorded.Legacy ->
                    active == settings &&
                        recorded.value.providerId == binding.config.providerId &&
                        recorded.value.model == binding.config.model
            }
        }
    }
    if (!bindingMatches) return null
    val base = (resolved.commit as LlmRequestMeta).totalTokens ?: return null
    val deltaCommits = suffix.filter {
        it.commitIndex > resolved.commitIndex &&
            (it.commit.commitType in CommitType.IndexCommitTypes || it.commit.commitType in CommitType.WorkCommitTypes)
    }.map { it.commit }
    val deltaTokens = if (deltaCommits.isEmpty()) {
        0L
    } else {
        estimateResponsesSuffixTokens(deltaCommits, binding.protocol, agentId, frontier.revertClock.value)
    }
    val total = if (deltaTokens > Long.MAX_VALUE - base) Long.MAX_VALUE else base + deltaTokens
    return EstimatedContextUsage(total, resolved.commitIndex)
}

internal val ResponsesReceiptTypes = setOf(CommitType.LogOther, CommitType.LogProviderRequest)

internal fun AgentCommit.responsesReceipt(): TokenCountDiagnostics? = when (this) {
    is StableResponsesObservation -> diagnostics
    is LlmRequestMeta.Response -> diagnostics
    else -> null
}

internal data class CompletedAttempt(
    val response: Response,
    val items: List<ResponseItem.HistoryItem>,
    val observed: ObservedResponseCompletion?,
    val estimatedTokens: Long?,
    val headers: OpenAiResponseHeaders?,
    val requestTurnState: String?,
    val windowId: String,
    val requestToken: Long?,
    val confirmedTurnState: String?,
    val stagedCandidate: ResponsesTurnCandidate? = null,
) {
    fun diagnostics(
        settings: KodexAgentSettings,
        config: LlmConfig.Responses,
        summary: ResponsesRequestDiagnostics,
    ): TokenCountDiagnostics = TokenCountDiagnostics(
        turnId = settings.turnId,
        windowId = windowId,
        requestedModel = config.model.value,
        requestedReasoningEffort = config.effort.wireName,
        requestedServiceTier = (config as? LlmConfig.Codex)?.tier?.requestValue,
        responseId = response.id.takeIf(String::isNotBlank),
        requestId = headers?.requestId,
        model = response.model,
        serviceTier = response.serviceTier,
        turnStateSent = requestTurnState != null,
        turnStateReceived = headers?.turnState?.isNotBlank() == true,
        turnStateAdopted = confirmedTurnState != null && confirmedTurnState != requestTurnState,
        reasoningRemovals = observed?.reasoningRemovals?.takeIf { it.isNotEmpty() },
        responses = summary,
    )

    /** @return null when neither a TPS sample nor a valid context total is available. */
    fun requestMeta(
        retries: Int,
        diagnostics: TokenCountDiagnostics,
        privateBinding: CompactionPrivateBinding? = null,
    ): LlmRequestMeta? {
        val total = (response.usage?.totalTokens ?: observed?.reportedTotalTokens)?.takeIf { it >= 0 }
        val elapsed = observed?.elapsed?.inWholeNanoseconds?.takeIf { it in 1L until Long.MAX_VALUE }
        // Unlike Gemini, Responses estimates only missing counts; a negative report invalidates the sample.
        val output = (response.usage?.outputTokens ?: observed?.reportedOutputTokens ?: estimatedTokens)?.takeIf { it >= 0 }
        if (elapsed == null || output == null) return total?.let { LlmRequestMeta.Usage(it) }
        return LlmRequestMeta.Response(
            totalTokens = total,
            elapsedNanoseconds = elapsed,
            outputTokens = output,
            usage = response.usage,
            retries = retries,
            diagnostics = diagnostics,
            ttftNanoseconds = observed.ttftNanoseconds,
            totalElapsedNanoseconds = observed.totalElapsedNanoseconds,
            privateBinding = privateBinding,
        )
    }
}

internal fun responseCommits(
    items: List<ResponseItem.HistoryItem>,
    protocol: OpenAiResponsesProtocol,
    tools: List<ToolSpec>,
    endsTurn: Boolean = true,
): Pair<List<AgentCommit>, List<PendingToolDraft>> {
    val commits = mutableListOf<AgentCommit>()
    val pending = mutableListOf<PendingToolDraft>()
    var search: ResponseItem.ServerToolSearchCall? = null
    var candidate: Pair<Int, Boolean>? = null
    val policy = protocol.policy
    for ((index, raw) in items.withIndex()) {
        val item = policy.output(raw, index, tools)
        when (item) {
            is ResponseItem.Message -> when (item.role) {
                MessageRole.User -> {
                    commits += StableUserMessage(item.content)
                    candidate = null
                }
                MessageRole.Developer -> error("Unexpected developer output")
                MessageRole.Assistant -> {
                    commits += AssistantMessage.Commentary(item.content, item.id)
                    val hasContent = item.content.any { part ->
                        when (part) {
                            is ContentItem.InputText -> part.text.isNotBlank()
                            is ContentItem.OutputText -> part.text.isNotBlank()
                            is ContentItem.InputImage -> part.imageUrl.isNotBlank()
                        }
                    }
                    val explicitFinal = when (item.phase) {
                        null -> false
                        MessagePhase.FinalAnswer -> true
                        MessagePhase.Commentary -> null
                    }
                    candidate = if (hasContent && explicitFinal != null) commits.lastIndex to explicitFinal else null
                }
                MessageRole.Tool -> error("Unexpected tool-role message in Responses output.")
            }
            is ResponseItem.AgentMessage -> error("Unexpected agent message output")
            is ResponseItem.Reasoning -> {
                commits += StableReasoning(item)
                val isOpaque = !item.encryptedContent.isNullOrBlank() &&
                    item.summary.isEmpty() &&
                    item.content.isNullOrEmpty()
                if (!isOpaque && candidate?.second != true) {
                    candidate = null
                }
            }
            is ResponseItem.WebSearchCall -> {
                commits += StableWebSearchCall(item)
                candidate = null
            }
            is ResponseItem.ImageGenerationCall -> {
                commits += StableImageGenerationCall(item)
                candidate = null
            }
            is ResponseItem.ToolCall -> {
                require(pending.none { it.callId == item.callId }) { "Duplicate pending tool call id: ${item.callId}" }
                pending += item.toPendingToolDraft()
            }
            is ResponseItem.ServerToolSearchCall -> {
                check(search == null) { "Overlapping server tool-search calls." }
                search = item
            }
            is ResponseItem.ServerToolSearchOutput -> {
                commits += StableServerToolSearch(checkNotNull(search) { "Server tool-search output has no call." }, item)
                search = null
                candidate = null
            }
            else -> error("Unexpected Responses output item: ${item::class.simpleName}.")
        }
    }
    check(search == null) { "Server tool-search call completed without an output." }
    if (endsTurn && pending.isEmpty()) {
        val finalIndex = candidate?.first
        if (finalIndex != null) {
            val message = commits[finalIndex] as AssistantMessage
            commits[finalIndex] = AssistantMessage.Final(message.content, message.id, MessagePhase.FinalAnswer)
        }
        if (commits.lastOrNull() !is AssistantMessage.Final) {
            // The provider closed the turn without a trailing final assistant item. Preserve the real
            // output ordering and finish the same batch without fabricating assistant content.
            commits += Completed.Success
        }
    }
    return commits to pending
}
