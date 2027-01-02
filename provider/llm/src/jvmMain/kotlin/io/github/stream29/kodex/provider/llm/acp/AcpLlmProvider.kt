package io.github.stream29.kodex.provider.llm.acp

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpEnvironmentOfflineException
import io.github.stream29.kodex.acp.backend.AcpLaunchKey
import io.github.stream29.kodex.acp.backend.AcpLocalCallClient
import io.github.stream29.kodex.acp.backend.projectionHash
import io.github.stream29.kodex.acp.backend.requireOnlineEnvironment
import io.github.stream29.kodex.acp.contract.AcpAttachFailure
import io.github.stream29.kodex.acp.contract.AcpCallPin
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.acp.contract.AcpPromptNotAttemptedException
import io.github.stream29.kodex.acp.contract.AcpSystemPromptDelivery
import io.github.stream29.kodex.acp.contract.AcpTransportClosedException
import io.github.stream29.kodex.acp.contract.AcpV1SessionUpdate
import io.github.stream29.kodex.acp.contract.AcpWriteStep
import io.github.stream29.kodex.acp.contract.MethodNotFound
import io.github.stream29.kodex.acp.contract.isAgyCommand
import io.github.stream29.kodex.acp.contract.isExternalMissingError
import io.github.stream29.kodex.agentcontext.prefix.contract.ContextScanRejected
import io.github.stream29.kodex.agentcontext.prefix.render.renderAcp
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.AcpTurn
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.AcpRemoteSnapshot
import io.github.stream29.kodex.agentstate.contract.PositionChanged
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentturn.contract.TurnAgentDeletedException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.env.protocol.AcpCallBinding
import io.github.stream29.kodex.env.protocol.AcpCallIdentity
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireMode
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalLeaseOrigin
import io.github.stream29.kodex.env.protocol.AcpLocalTarget
import io.github.stream29.kodex.env.protocol.AcpStreamMaxLineBytes
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.MaxAcpCredentialTtlMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalStagePayloadBytes
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.provider.llm.LlmTurn
import io.github.stream29.kodex.provider.llm.ModelInput
import io.github.stream29.kodex.provider.llm.ProviderAuthority
import io.github.stream29.kodex.provider.llm.ProviderStreamSink
import io.github.stream29.kodex.provider.llm.RejectedControl
import io.github.stream29.kodex.provider.llm.SampleGroup
import io.github.stream29.kodex.provider.llm.SamplingFailure
import io.github.stream29.kodex.provider.llm.WindowBranch
import io.github.stream29.kodex.provider.llm.WindowPrice
import io.github.stream29.kodex.provider.llm.checkpointItem
import io.github.stream29.kodex.provider.llm.resolveCompactionGroupOrigin
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

private val AcpProviderLogger = KotlinLogging.logger {}
private val AgyColdAttachTotalBudget: Duration = 45.seconds
private val AgyColdAttachAttemptTimeout: Duration = 20.seconds
private val AgyColdAttachRetryBackoff: Duration = 100.milliseconds
private const val ColdTranscriptCharBudget: Int = 8_000
private const val EnvWaitVerifyIntervalSeconds: Long = 40L
private const val WorstCaseSessionIdSample: String = "00000000-0000-0000-0000-000000000000"

internal const val AcpInterruptedWorkContinuationPrompt: String =
    "The previous execution was interrupted before a confirmed completion. " +
        "First inspect the actual outcome, already committed tool results, and external side effects; " +
        "if you were waiting on an event, resume awaiting the original event IDs; " +
        "consume any result that already exists instead of repeating completed work; " +
        "do not automatically redo non-idempotent actions whose outcome cannot be verified. " +
        "Continue in the conversation's language."

internal const val AcpRecoveryContinuationPrompt: String = AcpInterruptedWorkContinuationPrompt

internal const val AcpSettledWorkContinuationPrompt: String =
    "The pending wait or tool operation has settled; continue the task in the conversation's language."

/**
 * Narrow per-Agent native-ask storage port bound by `BackendLlmProvider` to the same Agent's storage.
 * Has no default no-op implementations. Pass `expected = input.boundary` for pre-attach/pre-compact
 * checks, or `expected = null` for post-drain handover verification at the live execution boundary.
 */
internal interface AcpNativeAskPort {
    suspend fun inspectObligations(expected: ExecutionBoundary?, cursor: AcpSessionCursor): AcpQuestionObligations
    suspend fun createNativeAsk(
        questions: RequestUserInputArgs,
        source: AskUserSource.AcpNative,
        fence: AcpNativeAskDispatchFence,
    ): AskUserCreation
    suspend fun withdrawPendingNativeAsks(fence: AcpNativeAskDispatchFence): Boolean
}

/** Outcome of one native ACP `/compact` invocation on an existing external session `E`. */
internal sealed interface AcpNativeCompactResult {
    data class RetainedCursor(val cursor: AcpSessionCursor, val usage: AcpContextUsage? = null) : AcpNativeCompactResult
    data object Unsupported : AcpNativeCompactResult
    data object NotAttempted : AcpNativeCompactResult
    data object Unconfirmed : AcpNativeCompactResult
}

/** Narrow read-only preemption and lease checks consumed by [AcpLlmProvider] during a single call. */
internal interface AcpTurnPreemptionSignals {
    fun observePreemptingControls(): Flow<Unit>
    suspend fun hasValidPreemptingControl(): Boolean
    suspend fun holdsTurnLease(): Boolean
}

private class DefaultAcpTurnPreemptionSignals(private val agentId: AgentId) : AcpTurnPreemptionSignals {
    override fun observePreemptingControls(): Flow<Unit> = emptyFlow()
    override suspend fun hasValidPreemptingControl(): Boolean = false
    override suspend fun holdsTurnLease(): Boolean = currentCoroutineContext()[AcpTurn]?.agentId == agentId
}

/**
 * Cancellable environment-availability wait for Q pure-user Steer prechecks.
 * Wakes on environment online transitions, control version updates, directory/settings changes,
 * and ACP client deletion/catalog changes.
 */
internal suspend fun awaitAcpEnvironmentOnline(
    agentId: AgentId,
    settings: KodexAgentSettings,
    configService: AcpClientConfigService,
    envProvider: AcpEnvironmentBridgeProvider,
    activeOwner: suspend (AgentId) -> UserContext?,
    verifyAuthority: suspend () -> Unit,
    currentControlsVersion: suspend () -> Long,
    observeControlsVersion: () -> Flow<Long>,
    baselineControlsVersion: Long? = null,
    observeDirectoryChanges: () -> Flow<Unit> = { emptyFlow() },
): AcpEnvironmentWaitResult {
    currentCoroutineContext().ensureActive()
    verifyAuthority()
    val runner = settings.runner as? AgentRunnerSettings.Acp
        ?: throw ProviderUnavailableException("acp", "Expected AgentRunnerSettings.Acp for ACP environment wait.")
    val key = AcpBridgeKey(agentId, settings.cwd, runner.providerConfig.value.clientConfigId)
    val client = resolveClientOrUnavailable(key, configService, activeOwner)
    val envId = client.environmentId
    val initialEnvironment = envProvider.resolveEnvironmentById(envId)
    if (initialEnvironment?.online == true) return AcpEnvironmentWaitResult.AlreadyOnline

    val baseline = baselineControlsVersion ?: currentControlsVersion()
    return coroutineScope {
        val outcome = CompletableDeferred<AcpEnvironmentWaitResult>()
        val catalogSignals = Channel<Unit>(Channel.CONFLATED)
        val deletionHook = configService.onClientDeleted { if (it == key.clientConfigId) catalogSignals.trySend(Unit) }
        val envWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            envProvider.observeEnvironments()
                .map { list -> list.firstOrNull { it.environmentId == envId } }
                .onStart { emit(initialEnvironment) }
                .distinctUntilChangedBy { desc -> desc?.let { Triple(it.owner, it.online, it.generation) } }
                .drop(1)
                .collect { desc ->
                    if (desc?.online == true) {
                        try {
                            verifyAuthority()
                            resolveClientOrUnavailable(key, configService, activeOwner)
                            outcome.complete(AcpEnvironmentWaitResult.EnvironmentOnline)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            outcome.completeExceptionally(failure)
                        }
                    } else {
                        catalogSignals.trySend(Unit)
                    }
                }
        }
        val controlsWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            observeControlsVersion().collect { if (it > baseline) outcome.complete(AcpEnvironmentWaitResult.ControlsChanged) }
        }
        val directoryWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            observeDirectoryChanges().collect { outcome.complete(AcpEnvironmentWaitResult.ControlsChanged) }
        }
        val catalogWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            configService.streamCatalogNonce().drop(1).collect { catalogSignals.trySend(Unit) }
        }
        val verifier = launch(start = CoroutineStart.UNDISPATCHED) {
            while (isActive) {
                if (withTimeoutOrNull(EnvWaitVerifyIntervalSeconds.seconds) { catalogSignals.receiveCatching().isClosed } == true) {
                    return@launch
                }
                ensureActive()
                try {
                    resolveClientOrUnavailable(key, configService, activeOwner)
                } catch (unavailable: ProviderUnavailableException) {
                    outcome.completeExceptionally(unavailable); return@launch
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Ignore transient lookup glitches while offline.
                }
            }
        }
        try {
            if (!outcome.isCompleted) {
                verifyAuthority()
                resolveClientOrUnavailable(key, configService, activeOwner)
                if (envProvider.resolveEnvironmentById(envId)?.online == true) {
                    outcome.complete(AcpEnvironmentWaitResult.EnvironmentOnline)
                } else if (currentControlsVersion() > baseline) {
                    outcome.complete(AcpEnvironmentWaitResult.ControlsChanged)
                }
            }
            outcome.await()
        } finally {
            deletionHook.close(); catalogSignals.close()
            envWatcher.cancel(); controlsWatcher.cancel(); directoryWatcher.cancel(); catalogWatcher.cancel(); verifier.cancel()
        }
    }
}

/**
 * Single-step stateless Worker-side ACP driver implementing frozen [LlmTurn] over single cursor `K`
 * and [DaemonAcpCallAdapter]. Performs no autonomous prompt/alert retry loops and writes no history
 * or pending tool snapshots directly.
 */
internal class AcpLlmProvider(
    private val agentId: AgentId,
    private val authority: ProviderAuthority,
    private val nativeAskPort: AcpNativeAskPort,
    private val configService: AcpClientConfigService,
    private val envProvider: AcpEnvironmentBridgeProvider,
    private val callClient: AcpLocalCallClient,
    private val activeOwner: suspend (AgentId) -> UserContext?,
    private val preemption: AcpTurnPreemptionSignals = DefaultAcpTurnPreemptionSignals(agentId),
    private val injectKodexSystemPrompt: Boolean = true,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val remoteContextRegistry: AcpRemoteContextRegistry = DefaultAcpRemoteContextRegistry,
) : LlmTurn {
    private val adapter = DaemonAcpCallAdapter(callClient, timeSource, remoteContextRegistry)

    internal suspend fun awaitEnvironmentOnline(
        settings: KodexAgentSettings,
        verifyAuthority: suspend () -> Unit,
        currentControlsVersion: suspend () -> Long,
        observeControlsVersion: () -> Flow<Long>,
        baselineControlsVersion: Long? = null,
        observeDirectoryChanges: () -> Flow<Unit> = { emptyFlow() },
    ): AcpEnvironmentWaitResult = awaitAcpEnvironmentOnline(
        agentId, settings, configService, envProvider, activeOwner, verifyAuthority,
        currentControlsVersion, observeControlsVersion, baselineControlsVersion, observeDirectoryChanges,
    )

    override suspend fun price(input: ModelInput): WindowPrice {
        currentCoroutineContext().ensureActive()
        requireAcpRunner(input.settings)
        val systemPromptAppend = if (injectKodexSystemPrompt) {
            input.prefix.resolve(input.settings, includeWorkspaceDocs = false).renderAcp()
        } else ""
        val reservedPrefix = systemPromptAppend.takeIf(String::isNotBlank)?.let { listOf(AcpPromptPart.Text(it)) }.orEmpty()
        val coldPlan = buildColdPrompt(input, input.acpCursor)
        val candidateParts = coldPlan.allParts.ifEmpty { listOf(AcpPromptPart.Text(AcpInterruptedWorkContinuationPrompt)) }
        val sessionSample = input.acpCursor?.externalSessionId ?: WorstCaseSessionIdSample
        val inputBytes = measureWorstCasePromptBytes(sessionSample, reservedPrefix, candidateParts)
        val capacity = minOf(AcpStreamMaxLineBytes, MaxAcpLocalStagePayloadBytes).toLong() + 1L
        return WindowPrice(inputTokens = inputBytes, reservedOutputTokens = 0L, capacity = capacity, autoCompactThreshold = null)
    }

    override suspend fun compactOnce(input: ModelInput, commandId: String?): CompactionPoint.Artifact? {
        currentCoroutineContext().ensureActive()
        requireAcpRunner(input.settings)
        authority.requireSend(input)
        return null
    }

    override fun close() = Unit

    override suspend fun sampleOnce(input: ModelInput, preview: ProviderStreamSink): SampleGroup {
        currentCoroutineContext().ensureActive()
        val runner = requireAcpRunner(input.settings)
        val head = input.boundary.head ?: throw rejectedPreSend(IllegalStateException("ACP cannot sample on an empty history."))
        authority.requireSend(input)
        if (preemption.hasValidPreemptingControl()) throw PositionChanged()

        val client = try {
            resolveClient(input.settings, runner)
        } catch (unavailable: AcpClientUnavailableException) {
            throw rejectedPreSend(ProviderUnavailableException(unavailable.clientConfigId, unavailable.message.orEmpty()))
        }
        val expectedGeneration = requireExpectedGeneration(client, null)
        val systemPromptAppend = resolveSystemPrompt(input, client, expectedGeneration)
        val remoteSnapshot = resolveRemoteSnapshotWithChecks(input, client, expectedGeneration) ?: throw PositionChanged()

        val candidateCursor = input.acpCursor
        val hotSessionId = if (candidateCursor != null) {
            val obligations = nativeAskPort.inspectObligations(input.boundary, candidateCursor)
            candidateCursor.externalSessionId.takeIf { obligations.clear }
        } else null

        val isAgy = isAgyCommand(client.command)
        val pin = AcpCallPin(input.boundary.frontier.revertClock.value, input.boundary.frontier.turnClock.value, compactCommandId = null)
        val mutationAuthority = buildMutationAuthority(input, client, expectedGeneration, pin, expectedSessionId = null)

        val (held, prepared) = acquireAndConfigureForSample(
            input, runner, client, expectedGeneration, pin, hotSessionId, systemPromptAppend, remoteSnapshot, isAgy, mutationAuthority,
        )

        var wireSendEntered = false
        var retireAfterUse = false
        var completedCleanly = false
        var ownershipLost = false
        var projector: AcpOutputProjector? = null
        val fence = AcpNativeAskDispatchFence(
            revertClock = input.boundary.frontier.revertClock,
            turnClock = input.boundary.frontier.turnClock,
            externalSessionId = held.binding.externalSessionId,
            bridgeId = held.binding.call.bridgeId,
            callId = held.binding.call.callId.value,
            attachmentGeneration = held.binding.attachmentGeneration,
        )

        try {
            currentCoroutineContext().ensureActive()
            authority.requireSend(input)
            requireExpectedGeneration(client, expectedGeneration)
            if (preemption.hasValidPreemptingControl()) throw PositionChanged()

            val (expectedModelTarget, expectedModelSource) = resolveExpectedAcpModel(
                runner.providerConfig.value.overrides, runner.frozenDefaultModel, client.defaults, allowRuntimeDefault = false,
            )
            val previousMeta = input.window.suffix.lastOrNull { it.commit is LlmRequestMeta }?.commit as? LlmRequestMeta
            val activeProjector = AcpOutputProjector(
                externalSessionId = held.binding.externalSessionId,
                fence = fence,
                isAgy = isAgy,
                nativeAskPort = nativeAskPort,
                preview = preview,
                previousContextTokens = previousMeta?.totalTokens,
                previousContextWindowTokens = previousMeta?.contextWindowTokens,
                verifyAuthority = {
                    currentCoroutineContext().ensureActive()
                    authority.requireSend(input)
                    requireExpectedGeneration(client, expectedGeneration)
                },
                latestConfigOptions = { held.configOptions },
            ).also { projector = it }

            val promptOutcome = runPromptWithSerialProjection(
                held = held,
                parts = prepared.parts,
                mutationAuthority = mutationAuthority,
                projector = activeProjector,
                remoteContextPlan = prepared.remoteContextPlan,
                beforeAuthorizeCheck = {
                    currentCoroutineContext().ensureActive()
                    authority.requireSend(input)
                    requireExpectedGeneration(client, expectedGeneration)
                    if (preemption.hasValidPreemptingControl()) return@runPromptWithSerialProjection false
                    if (isAgy) {
                        requireAgyActiveModelReady(
                            client, held.binding.externalSessionId, held.configOptions, expectedModelTarget, expectedModelSource, "prompt",
                        )
                    }
                    true
                },
                onWireSendEntered = { wireSendEntered = true },
            )

            val newCursor = AcpSessionCursor(client.id, input.settings.cwd, held.binding.externalSessionId, head)
            return when (promptOutcome) {
                AcpPromptOutcome.NotSent -> {
                    if (preemption.hasValidPreemptingControl()) throw PositionChanged()
                    if (held.cursorConsumed) {
                        retireAfterUse = true
                        throw exposedFailure(IllegalStateException("ACP prompt was not sent after remote mutation."))
                    }
                    retireAfterUse = held.shouldRetireOnAbort
                    throw transientPreSend(IllegalStateException("ACP prompt was not sent before authorization."))
                }
                is AcpPromptOutcome.TimedOut -> {
                    retireAfterUse = true
                    activeProjector.markQuarantined()
                    withdrawNativeAsksIfAttempted(activeProjector, fence)
                    throw exposedFailure(AcpCancelTimeoutException(held.binding.externalSessionId))
                }
                is AcpPromptOutcome.Completed -> {
                    val stopReason = promptOutcome.result.stopReason.withoutNul()
                    val cancels = promptOutcome.cancelWritesEntered
                    val cooperativeCancelled = promptOutcome.preemptionWon && cancels >= 1 && stopReason == "cancelled"
                    val cleanCompletion = cancels == 0 && !promptOutcome.dirtyCancelExit &&
                        !promptOutcome.quarantinedBeforeResend && !promptOutcome.disconnectedUnexpectedly && !promptOutcome.preemptionWon
                    if (!cleanCompletion) retireAfterUse = true

                    when (val projected = activeProjector.finalize(promptOutcome.result, input.settings, newCursor, cleanCompletion, cooperativeCancelled)) {
                        is AcpProjectedTurn.HandoverToNativeAsk -> {
                            currentCoroutineContext().ensureActive()
                            authority.requireSend(input)
                            if (prepared.remoteContextPlan.shouldRecordComplete && cleanCompletion) {
                                prepared.remoteContextPlan.fingerprint?.let { remoteContextRegistry.recordDelivered(held.attachmentKey, it) }
                            }
                            completedCleanly = true
                            SampleGroup(parts = projected.commits, tools = emptyList(), installCursor = newCursor)
                        }
                        is AcpProjectedTurn.CompletedFinal -> {
                            currentCoroutineContext().ensureActive()
                            authority.requireSend(input)
                            withdrawNativeAsksIfAttempted(activeProjector, fence)
                            if (projected.allowInstallCursor && cleanCompletion) {
                                if (prepared.remoteContextPlan.shouldRecordComplete) {
                                    prepared.remoteContextPlan.fingerprint?.let { remoteContextRegistry.recordDelivered(held.attachmentKey, it) }
                                }
                                completedCleanly = true
                                SampleGroup(parts = projected.commits, tools = emptyList(), installCursor = newCursor)
                            } else {
                                retireAfterUse = true; completedCleanly = true
                                SampleGroup(parts = projected.commits, tools = emptyList(), installCursor = null)
                            }
                        }
                        is AcpProjectedTurn.AnsweredAskNeedsDelivery -> { retireAfterUse = true; throw PositionChanged() }
                        is AcpProjectedTurn.Failed -> {
                            retireAfterUse = retireAfterUse || projected.retireAttachment
                            withdrawNativeAsksIfAttempted(activeProjector, fence)
                            throw exposedFailure(IllegalStateException(projected.message))
                        }
                    }
                }
            }
        } catch (failure: Throwable) {
            if (failure.isOwnershipOrCancelEscape()) {
                ownershipLost = failure.isStrictOwnershipLoss()
                if (failure is CancellationException || !ownershipLost) {
                    withContext(NonCancellable) { projector?.let { withdrawNativeAsksIfAttempted(it, fence, primary = failure) } }
                }
                throw failure
            }
            retireAfterUse = true
            withContext(NonCancellable) { projector?.let { withdrawNativeAsksIfAttempted(it, fence, primary = failure) } }
            if (failure is SamplingFailure) throw failure
            throw classifyPromptFailure(failure, wireSendEntered = wireSendEntered || held.cursorConsumed)
        } finally {
            withContext(NonCancellable) {
                val activeProjector = projector
                if (activeProjector != null && activeProjector.hasAttemptedNativeAsk && !activeProjector.handoverConfirmed && !ownershipLost) {
                    runCatching { nativeAskPort.withdrawPendingNativeAsks(fence) }.onFailure { if (it is CancellationException) throw it }
                }
                val shouldRetire = retireAfterUse || held.dirty || held.remoteOutcomeUnknown ||
                    (!completedCleanly && (held.shouldRetireOnAbort || held.remoteConfigMutated || held.cursorConsumed))
                adapter.release(held, retireAfterUse = shouldRetire)
                adapter.clearSettledCallIfConfirmed(held)
            }
        }
    }

    /**
     * Runs one native ACP `/compact` on an existing external session `E` bound to `input.acpCursor`.
     * Never creates a fresh session, never advances `cursor.through`, never falls back to summary on
     * unknown/post-authorize failure, and never clears the call ledger unless settlement is confirmed.
     */
    internal suspend fun compactNativeOnce(input: ModelInput, commandId: String): AcpNativeCompactResult {
        require(commandId.isNotBlank()) { "ACP native compaction requires a non-blank commandId." }
        currentCoroutineContext().ensureActive()
        val runner = input.settings.runner as? AgentRunnerSettings.Acp ?: return AcpNativeCompactResult.Unsupported
        val cursor = input.acpCursor ?: return AcpNativeCompactResult.Unsupported
        authority.requireSend(input)

        val obligations = nativeAskPort.inspectObligations(input.boundary, cursor)
        if (!obligations.clear) return AcpNativeCompactResult.NotAttempted

        val (client, expectedGeneration, systemPromptAppend) = try {
            val resolvedClient = resolveClient(input.settings, runner)
            val generation = requireExpectedGeneration(resolvedClient, null)
            val rendered = if (injectKodexSystemPrompt) input.prefix.resolve(input.settings, includeWorkspaceDocs = false).renderAcp() else ""
            Triple(resolvedClient, generation, rendered)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (failure.isStrictOwnershipLoss()) throw failure
            when (failure) {
                is AcpClientUnavailableException, is AcpEnvironmentOfflineException,
                is ProviderUnavailableException, is ContextScanRejected,
                -> return AcpNativeCompactResult.NotAttempted
                else -> throw failure
            }
        }

        val isAgy = isAgyCommand(client.command)
        val pin = AcpCallPin(input.boundary.frontier.revertClock.value, input.boundary.frontier.turnClock.value, compactCommandId = commandId)
        val compactAuthority = buildMutationAuthority(input, client, expectedGeneration, pin, expectedSessionId = cursor.externalSessionId)
        val launchHash = AcpLaunchKey(client.environmentId, client.command, client.args).projectionHash()
        val systemPromptArg = systemPromptAppend.takeIf { injectKodexSystemPrompt && it.isNotBlank() }

        var heldForCompact: HeldLocalAcpSession? = null
        var retireCompact = false
        var retained = false
        try {
            when (val outcome = acquireExistingOnly(client, expectedGeneration, input.settings.cwd.path, launchHash, systemPromptArg, cursor.externalSessionId, pin)) {
                is AcpLocalAcquireOutcome.Acquired -> {
                    val held = HeldLocalAcpSession(
                        outcome.binding, client, outcome.origin, outcome.configOptions, outcome.configRev, outcome.nativeCompact,
                    ).also { heldForCompact = it }
                    if (outcome.origin != AcpLocalLeaseOrigin.Reused) remoteContextRegistry.invalidateAgent(agentId)
                    if (outcome.origin == AcpLocalLeaseOrigin.Created || held.binding.externalSessionId != cursor.externalSessionId) {
                        retireCompact = true; return AcpNativeCompactResult.NotAttempted
                    }
                    if (!held.nativeCompact) return AcpNativeCompactResult.Unsupported

                    try {
                        adapter.applyConfigPlan(
                            held = held, operation = "compact",
                            configOverrides = runner.providerConfig.value.overrides, frozenDefaultModel = runner.frozenDefaultModel,
                            includeDefaults = false, includeAgyFixedMode = false, isAgy = isAgy, requireActiveModelAtEnd = isAgy,
                            authority = compactAuthority,
                            beforeWrite = { currentCoroutineContext().ensureActive(); authority.requireSend(input); requireExpectedGeneration(client, expectedGeneration) },
                            afterWriteCheck = { requireExpectedGeneration(client, expectedGeneration) },
                            isEnvStillOnline = { isEnvironmentOnlineAt(client, expectedGeneration) },
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        if (failure.isStrictOwnershipLoss()) throw failure
                        retireCompact = true
                        return if (held.remoteOutcomeUnknown || held.cursorConsumed) AcpNativeCompactResult.Unconfirmed
                        else AcpNativeCompactResult.NotAttempted
                    }

                    return when (
                        val result = adapter.executeNativeCompact(
                            held = held, authority = compactAuthority,
                            beforeAuthorize = { currentCoroutineContext().ensureActive(); authority.requireSend(input); requireExpectedGeneration(client, expectedGeneration); true },
                            onConfigObserved = { options -> held.configOptions = options; adapter.publishConfig(held) },
                            canSendStopCancel = preemption::holdsTurnLease,
                        )
                    ) {
                        is AcpNativeCompactOutcome.CompletedEndTurn -> {
                            check(result.binding == held.binding && result.binding.externalSessionId == cursor.externalSessionId && result.canRestoreCursor) {
                                "ACP /compact completion did not match expected cursor session."
                            }
                            retained = true
                            AcpNativeCompactResult.RetainedCursor(cursor = cursor, usage = result.result.usage)
                        }
                        is AcpNativeCompactOutcome.NotSent -> {
                            retireCompact = true
                            when {
                                held.cursorConsumed -> AcpNativeCompactResult.Unconfirmed
                                result.stage == "compact_unsupported" -> AcpNativeCompactResult.Unsupported
                                else -> AcpNativeCompactResult.NotAttempted
                            }
                        }
                        is AcpNativeCompactOutcome.Rejected -> {
                            retireCompact = true
                            val rpc = result.rpcFailure
                            when {
                                rpc?.code == MethodNotFound -> AcpNativeCompactResult.Unsupported
                                rpc?.isExternalMissingError() == true -> {
                                    remoteContextRegistry.invalidateAgent(agentId); AcpNativeCompactResult.NotAttempted
                                }
                                else -> AcpNativeCompactResult.Unconfirmed
                            }
                        }
                        is AcpNativeCompactOutcome.Unconfirmed -> { retireCompact = true; AcpNativeCompactResult.Unconfirmed }
                    }
                }
                AcpLocalAcquireOutcome.ExternalMissing -> { remoteContextRegistry.invalidateAgent(agentId); return AcpNativeCompactResult.NotAttempted }
                AcpLocalAcquireOutcome.EmptyAgyCatalog, AcpLocalAcquireOutcome.Disconnected, AcpLocalAcquireOutcome.Busy,
                AcpLocalAcquireOutcome.Stale, AcpLocalAcquireOutcome.NeedsProcess, is AcpLocalAcquireOutcome.Failed,
                -> return AcpNativeCompactResult.NotAttempted
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            retireCompact = true
            if (failure.isStrictOwnershipLoss()) throw failure
            val held = heldForCompact
            if (held != null && (held.remoteOutcomeUnknown || held.cursorConsumed)) return AcpNativeCompactResult.Unconfirmed
            if (failure is AcpEnvironmentOfflineException || AcpProviderSupport.isDisconnectError(failure)) return AcpNativeCompactResult.NotAttempted
            throw failure
        } finally {
            heldForCompact?.let { held ->
                withContext(NonCancellable) {
                    val shouldRetire = retireCompact || held.dirty || held.remoteOutcomeUnknown ||
                        (!retained && (held.shouldRetireOnAbort || held.remoteConfigMutated || held.cursorConsumed))
                    adapter.release(held, retireAfterUse = shouldRetire)
                    adapter.clearSettledCallIfConfirmed(held)
                }
            }
        }
    }

    private suspend fun acquireAndConfigureForSample(
        input: ModelInput,
        runner: AgentRunnerSettings.Acp,
        client: AcpClientConfig,
        expectedGeneration: Long,
        pin: AcpCallPin,
        hotSessionId: String?,
        systemPromptAppend: String,
        remoteSnapshot: AcpRemoteSnapshot,
        isAgy: Boolean,
        mutationAuthority: AcpCallMutationAuthority,
    ): Pair<HeldLocalAcpSession, PreparedPrompt> {
        val launchHash = AcpLaunchKey(client.environmentId, client.command, client.args).projectionHash()
        val systemPromptArg = systemPromptAppend.takeIf { injectKodexSystemPrompt && it.isNotBlank() }
        var targetSessionId = hotSessionId
        val activity = AttachRecoveryActivity(client, timeSource, isAgy)

        while (true) {
            currentCoroutineContext().ensureActive()
            authority.requireSend(input)
            requireExpectedGeneration(client, expectedGeneration)
            if (preemption.hasValidPreemptingControl()) throw PositionChanged()

            activity.recordAttempt()
            var heldForCleanup: HeldLocalAcpSession? = null
            var handedOff = false
            var doNotRetrySameSession = false
            val attemptTimeout = activity.nextAttemptTimeout()
            val retryFailure: AcpAttachFailure = try {
                val sid = targetSessionId
                val acquireResult = runWithAttachTimeout("acquire", attemptTimeout) {
                    if (sid != null) acquireExistingOnly(client, expectedGeneration, input.settings.cwd.path, launchHash, systemPromptArg, sid, pin)
                    else acquireFreshCold(client, expectedGeneration, input.settings.cwd.path, systemPromptArg, pin)
                }
                when (acquireResult) {
                    is AcpLocalAcquireOutcome.Acquired -> {
                        val held = HeldLocalAcpSession(
                            acquireResult.binding, client, acquireResult.origin,
                            acquireResult.configOptions, acquireResult.configRev, acquireResult.nativeCompact,
                        ).also { heldForCleanup = it }
                        if (acquireResult.origin != AcpLocalLeaseOrigin.Reused) remoteContextRegistry.invalidateAgent(agentId)

                        // Validate prompt byte budget BEFORE mutating remote config or consuming K.
                        val prepared = prepareFinalPrompt(
                            input, held, acquireResult.origin, acquireResult.systemPromptDelivery,
                            systemPromptAppend, remoteSnapshot, input.acpCursor,
                        )
                        val includeDefaults = acquireResult.origin == AcpLocalLeaseOrigin.Created
                        adapter.applyConfigPlan(
                            held = held, operation = "attach",
                            configOverrides = runner.providerConfig.value.overrides, frozenDefaultModel = runner.frozenDefaultModel,
                            includeDefaults = includeDefaults, includeAgyFixedMode = isAgy && includeDefaults,
                            isAgy = isAgy, requireActiveModelAtEnd = isAgy, authority = mutationAuthority,
                            beforeWrite = {
                                currentCoroutineContext().ensureActive()
                                authority.requireSend(input)
                                requireExpectedGeneration(client, expectedGeneration)
                                if (preemption.hasValidPreemptingControl()) throw AcpAttachPreemptedCancellation()
                            },
                            afterWriteCheck = { requireExpectedGeneration(client, expectedGeneration) },
                            isEnvStillOnline = { isEnvironmentOnlineAt(client, expectedGeneration) },
                        )
                        if (held.configOptions.isNotEmpty() && !(isAgy && listModels(held.configOptions).isEmptyCatalog)) {
                            activeOwner(agentId)?.let { owner ->
                                runCatching { configService.cacheClientConfigOptions(owner, client, held.configOptions) }
                                    .onFailure { if (it is CancellationException) throw it }
                            }
                        }
                        currentCoroutineContext().ensureActive()
                        authority.requireSend(input)
                        requireExpectedGeneration(client, expectedGeneration)
                        if (preemption.hasValidPreemptingControl()) throw PositionChanged()
                        handedOff = true
                        return held to prepared
                    }
                    AcpLocalAcquireOutcome.ExternalMissing -> {
                        remoteContextRegistry.invalidateAgent(agentId)
                        if (targetSessionId != null) {
                            AcpProviderLogger.info { "ACP session '$targetSessionId' no longer exists; falling back to cold attach." }
                            targetSessionId = null; continue
                        }
                        throw buildAttachFailure("attach", "open", client, "ACP cold open reported external_missing.", retryable = false)
                    }
                    AcpLocalAcquireOutcome.EmptyAgyCatalog ->
                        buildEmptyModelCatalogFailure("attach", client, targetSessionId, listModels(null), retryable = true)
                    AcpLocalAcquireOutcome.Disconnected -> throw AcpEnvironmentOfflineException(client.environmentId)
                    AcpLocalAcquireOutcome.Busy -> buildAttachFailure("attach", "acquire", client, "ACP process slot is busy.", retryable = true)
                    AcpLocalAcquireOutcome.Stale -> throw RecoverableTurnInterruptionException("ACP attachment identity became stale during acquire.")
                    AcpLocalAcquireOutcome.NeedsProcess -> buildAttachFailure("attach", "acquire", client, "ACP process is unavailable.", retryable = true)
                    is AcpLocalAcquireOutcome.Failed ->
                        buildAttachFailure("attach", acquireResult.stage, client, acquireResult.message, retryable = acquireResult.retryable)
                }
            } catch (_: AcpAttachPreemptedCancellation) {
                throw PositionChanged()
            } catch (timedOut: StageTimedOutInternal) {
                buildAttachFailure("attach", timedOut.stage, client, timedOut.message ?: "ACP attach timed out.", retryable = isAgy)
            } catch (failure: AcpAttachFailure) {
                failure
            } finally {
                if (!handedOff) {
                    heldForCleanup?.let { held ->
                        if (held.doNotReattachSameSession || held.cursorConsumed || held.remoteConfigMutated) doNotRetrySameSession = true
                        withContext(NonCancellable) {
                            adapter.release(held, retireAfterUse = held.shouldRetireOnAbort || held.remoteConfigMutated)
                            adapter.clearSettledCallIfConfirmed(held)
                        }
                    }
                }
            }

            currentCoroutineContext().ensureActive()
            authority.requireSend(input)
            requireExpectedGeneration(client, expectedGeneration)
            if (doNotRetrySameSession) {
                throw SamplingFailure(
                    SamplingFailure.Kind.Rejected,
                    exposed = heldForCleanup?.cursorConsumed == true || heldForCleanup?.remoteConfigMutated == true,
                    retryAfterMs = null,
                    cause = activity.terminate(retryFailure),
                )
            }
            if (!activity.tryConsumeRetry(retryFailure)) {
                val terminated = activity.terminate(retryFailure)
                throw if (retryFailure.retryable) transientPreSend(terminated) else rejectedPreSend(terminated)
            }
            if (preemption.hasValidPreemptingControl()) throw PositionChanged()
            delay(AgyColdAttachRetryBackoff)
        }
    }

    private suspend fun <T> runWithAttachTimeout(stage: String, attemptTimeout: Duration?, block: suspend () -> T): T =
        if (attemptTimeout == null) {
            withAttachStageBudget(stage, null, block)
        } else {
            val ms = attemptTimeout.inWholeMilliseconds
            if (ms <= 0L) throw StageTimedOutInternal(stage)
            withTimeoutOrNull(ms) { block() } ?: throw StageTimedOutInternal(stage)
        }

    private suspend fun acquireExistingOnly(
        client: AcpClientConfig, expectedGeneration: Long, cwdPath: String, launchHash: String,
        systemPromptArg: String?, externalSessionId: String, pin: AcpCallPin,
    ): AcpLocalAcquireOutcome {
        val existing = adapter.lookupLiveBinding(
            agentId, client.environmentId, expectedGeneration, client.id, cwdPath, launchHash, externalSessionId, pin,
        )
        if (existing != null) {
            val (call, binding) = existing
            val target = AcpLocalTarget(call, client.command, client.args, systemPromptArg)
            val reused = adapter.acquire(target, AcpLocalAcquireMode.Reuse(externalSessionId, binding.attachmentGeneration))
            if (reused !== AcpLocalAcquireOutcome.NeedsProcess && reused !== AcpLocalAcquireOutcome.Stale) return reused
        }
        val freshTarget = AcpLocalTarget(newCallIdentity(client, expectedGeneration, cwdPath, pin), client.command, client.args, systemPromptArg)
        return adapter.acquire(freshTarget, AcpLocalAcquireMode.Open(externalSessionId, null, MaxAcpCredentialTtlMillis))
    }

    private suspend fun acquireFreshCold(
        client: AcpClientConfig, expectedGeneration: Long, cwdPath: String, systemPromptArg: String?, pin: AcpCallPin,
    ): AcpLocalAcquireOutcome {
        val freshTarget = AcpLocalTarget(newCallIdentity(client, expectedGeneration, cwdPath, pin), client.command, client.args, systemPromptArg)
        return adapter.acquire(freshTarget, AcpLocalAcquireMode.Open(null, null, MaxAcpCredentialTtlMillis))
    }

    private suspend fun newCallIdentity(client: AcpClientConfig, expectedGeneration: Long, cwdPath: String, pin: AcpCallPin): AcpCallIdentity {
        val turnLease = checkNotNull(currentCoroutineContext()[AcpTurn]?.takeIf { it.agentId == agentId }) {
            "Missing AcpTurn context for agent ${agentId.value}."
        }.lease
        return AcpCallIdentity(
            agentId, turnLease.value, ExecutionCallId(UUID.randomUUID().toString()),
            EnvironmentId(client.environmentId), ConnectionGeneration(expectedGeneration),
            UUID.randomUUID().toString(), "${agentId.value}.${UUID.randomUUID()}", client.id, cwdPath, pin,
        )
    }

    private suspend fun runPromptWithSerialProjection(
        held: HeldLocalAcpSession,
        parts: List<AcpPromptPart>,
        mutationAuthority: AcpCallMutationAuthority,
        projector: AcpOutputProjector,
        remoteContextPlan: RemoteContextPlan,
        beforeAuthorizeCheck: suspend () -> Boolean,
        onWireSendEntered: () -> Unit,
    ): AcpPromptOutcome = coroutineScope {
        val updates = Channel<AcpV1SessionUpdate>(Channel.UNLIMITED)
        val promptDeferred = async {
            try {
                adapter.executePrompt(
                    held = held, parts = parts, authority = mutationAuthority,
                    preemptingControlChanges = preemption.observePreemptingControls(),
                    beforeAuthorizeCheck = beforeAuthorizeCheck,
                    onWireSendEntered = {
                        if (remoteContextPlan.part != null || remoteContextPlan.invalidatesReuse) {
                            remoteContextRegistry.invalidate(held.attachmentKey)
                        }
                        onWireSendEntered()
                    },
                    onUpdate = { updates.trySend(it) },
                    onConfigObserved = { options -> held.configOptions = options; adapter.publishConfig(held) },
                    onCompactSupport = { supported -> held.nativeCompact = supported },
                    onQuarantineRequired = { projector.markQuarantined(); remoteContextRegistry.invalidate(held.attachmentKey) },
                    canSendStopCancel = preemption::holdsTurnLease,
                    canPreempt = preemption::hasValidPreemptingControl,
                )
            } finally {
                updates.close()
            }
        }
        try {
            // Drain all buffered frames and derived native-ask writes serially before prompt settlement.
            for (update in updates) projector.applyUpdate(update)
            promptDeferred.await()
        } catch (failure: Throwable) {
            projector.markQuarantined(); updates.cancel()
            withContext(NonCancellable) { if (promptDeferred.isActive) promptDeferred.cancelAndJoin() }
            throw failure
        }
    }

    private suspend fun withdrawNativeAsksIfAttempted(
        projector: AcpOutputProjector, fence: AcpNativeAskDispatchFence, primary: Throwable? = null,
    ) {
        if (!projector.hasAttemptedNativeAsk || projector.handoverConfirmed) return
        try {
            nativeAskPort.withdrawPendingNativeAsks(fence)
        } catch (cleanupFailure: Throwable) {
            if (cleanupFailure is CancellationException) throw cleanupFailure
            if (cleanupFailure.isStrictOwnershipLoss()) {
                if (primary != null) cleanupFailure.addSuppressedIfSafe(primary)
                throw cleanupFailure
            }
            if (primary != null) primary.addSuppressedIfSafe(cleanupFailure)
            else throw RecoverableTurnInterruptionException(
                "Could not confirm ACP native ask withdrawal for session '${fence.externalSessionId}'.", cleanupFailure,
            )
        }
    }

    private fun buildMutationAuthority(
        input: ModelInput, client: AcpClientConfig, expectedGeneration: Long, pin: AcpCallPin, expectedSessionId: String?,
    ): AcpCallMutationAuthority = object : AcpCallMutationAuthority {
        override suspend fun verifyAuthority(binding: AcpCallBinding, step: AcpWriteStep) {
            currentCoroutineContext().ensureActive(); authority.requireSend(input); requireExpectedGeneration(client, expectedGeneration)
        }

        override suspend fun consumeCursorBeforeFirstMutation(binding: AcpCallBinding, step: AcpWriteStep) {
            currentCoroutineContext().ensureActive()
            if (expectedSessionId != null && binding.externalSessionId != expectedSessionId) {
                throw IllegalStateException("ACP binding session '${binding.externalSessionId}' != expected '$expectedSessionId'.")
            }
            authority.requireAcpMutation(input, binding.externalSessionId, pin.compactCommandId)
            requireExpectedGeneration(client, expectedGeneration)
        }
    }

    private suspend fun resolveSystemPrompt(input: ModelInput, client: AcpClientConfig, expectedGeneration: Long): String {
        if (!injectKodexSystemPrompt) return ""
        return try {
            val rendered = input.prefix.resolve(input.settings, includeWorkspaceDocs = false).renderAcp()
            currentCoroutineContext().ensureActive(); authority.requireSend(input); requireExpectedGeneration(client, expectedGeneration)
            rendered
        } catch (rejected: ContextScanRejected) {
            throw rejectedPreSend(rejected)
        }
    }

    private suspend fun resolveRemoteSnapshotWithChecks(input: ModelInput, client: AcpClientConfig, expectedGeneration: Long): AcpRemoteSnapshot? {
        currentCoroutineContext().ensureActive(); authority.requireSend(input); requireExpectedGeneration(client, expectedGeneration)
        if (preemption.hasValidPreemptingControl()) return null
        val snapshot = try {
            input.prefix.resolveAcpRemote(input.settings)
        } catch (rejected: ContextScanRejected) {
            throw rejectedPreSend(rejected)
        }
        currentCoroutineContext().ensureActive(); authority.requireSend(input); requireExpectedGeneration(client, expectedGeneration)
        return if (preemption.hasValidPreemptingControl()) null else snapshot
    }

    private suspend fun resolveClient(settings: KodexAgentSettings, runner: AgentRunnerSettings.Acp): AcpClientConfig {
        val key = AcpBridgeKey(agentId, settings.cwd, runner.providerConfig.value.clientConfigId)
        val owner = activeOwner(key.agentId) ?: throw AcpClientUnavailableException(key.clientConfigId)
        val client = configService.bindClientConfig(owner, key.clientConfigId) ?: throw AcpClientUnavailableException(key.clientConfigId)
        if (client.environmentId != key.cwd.environmentId) {
            throw AcpClientUnavailableException(key.clientConfigId, "ACP client '${key.clientConfigId}' is not bound to environment '${key.cwd.environmentId}'.")
        }
        return client
    }

    private fun requireExpectedGeneration(client: AcpClientConfig, expectedGeneration: Long?): Long {
        val env = envProvider.requireOnlineEnvironment(client.environmentId)
        val gen = env.generation ?: error("Online environment '${client.environmentId}' is missing connection generation.")
        if (expectedGeneration != null && gen != expectedGeneration) {
            throw AcpEnvironmentOfflineException(client.environmentId, "The ACP environment connection changed.")
        }
        return gen
    }

    private fun isEnvironmentOnlineAt(client: AcpClientConfig, expectedGeneration: Long): Boolean =
        envProvider.resolveEnvironmentById(client.environmentId)?.let { it.online && it.generation == expectedGeneration } == true

    private fun requireAcpRunner(settings: KodexAgentSettings): AgentRunnerSettings.Acp =
        settings.runner as? AgentRunnerSettings.Acp
            ?: throw rejectedPreSend(IllegalArgumentException("AcpLlmProvider requires AgentRunnerSettings.Acp."))

    // =========================================================================
    // Single-Cursor K Prompt Projection (Hot vs Cold) & Remote Context Planning
    // =========================================================================

    private data class PreparedPrompt(val parts: List<AcpPromptPart>, val remoteContextPlan: RemoteContextPlan)

    private data class ColdPromptAssembly(val leadingContextParts: List<AcpPromptPart>, val trailingBusinessParts: List<AcpPromptPart>) {
        val allParts: List<AcpPromptPart> get() = leadingContextParts + trailingBusinessParts
    }

    private fun prepareFinalPrompt(
        input: ModelInput, held: HeldLocalAcpSession, origin: AcpLocalLeaseOrigin,
        systemPromptDelivery: AcpSystemPromptDelivery, systemPromptAppend: String,
        remoteSnapshot: AcpRemoteSnapshot, candidateCursor: AcpSessionCursor?,
    ): PreparedPrompt {
        val isCold = origin == AcpLocalLeaseOrigin.Created || candidateCursor == null
        val (leadingParts, trailingParts) = if (isCold) {
            val cold = buildColdPrompt(input, candidateCursor)
            cold.leadingContextParts to cold.trailingBusinessParts
        } else {
            emptyList<AcpPromptPart>() to buildHotBusinessParts(input, candidateCursor)
        }
        val fixedParts = leadingParts + trailingParts
        if (fixedParts.isEmpty()) {
            throw rejectedPreSend(IllegalStateException("ACP has no deliverable business input or explicit Resume to send."))
        }
        val reservedPrefixParts = if (
            injectKodexSystemPrompt && systemPromptAppend.isNotBlank() && systemPromptDelivery == AcpSystemPromptDelivery.FallbackRequired
        ) listOf(AcpPromptPart.Text(systemPromptAppend)) else emptyList()

        val remainingBytes = adapter.remainingPromptPartBytes(held.binding.externalSessionId, reservedPrefixParts, fixedParts)
        if (remainingBytes < 0L) {
            throw SamplingFailure(
                SamplingFailure.Kind.ContextLengthExceeded, exposed = held.cursorConsumed, retryAfterMs = null,
                cause = IllegalStateException("ACP prompt exceeds $AcpStreamMaxLineBytes-byte limit."),
            )
        }
        val deliveredFingerprint = if (origin == AcpLocalLeaseOrigin.Reused) remoteContextRegistry.get(held.attachmentKey) else null
        val remoteContextPlan = planRemoteContextSnapshot(remoteSnapshot, origin, deliveredFingerprint) { candidate ->
            adapter.encodedPromptPartBytes(candidate).toLong() <= remainingBytes
        }
        if (remoteContextPlan.budgetDropped) {
            AcpProviderLogger.warn {
                if (remoteContextPlan.part == null) "Dropping ACP remote context segment for agent=${agentId.value} due to prompt byte budget."
                else "Trimming tail entries from ACP remote context segment for agent=${agentId.value} due to prompt byte budget."
            }
        }
        return PreparedPrompt(leadingParts + listOfNotNull(remoteContextPlan.part) + trailingParts, remoteContextPlan)
    }

    /** Hot/restore projection: send strictly new business input after `cursor.through` or explicit Resume. */
    private fun buildHotBusinessParts(input: ModelInput, cursor: AcpSessionCursor): List<AcpPromptPart> {
        val branch = WindowBranch(agentId, input.boundary.frontier.revertClock)
        val newByOrigin = linkedMapOf<HistoryPosition, AgentCommit.Steerable>()
        val checkpoint = input.window.checkpoint?.commit as? CompactionPoint
        if (checkpoint != null) {
            val groups = checkpoint.windowState.groups
            for ((slotIdx, commit) in checkpoint.active.withIndex()) {
                val steerable = commit as? AgentCommit.Steerable ?: continue
                val group = groups.firstOrNull { slotIdx in it.first until it.end } ?: continue
                if (group.status != CompactionDelivery.Pending) continue
                val origin = resolveCompactionGroupOrigin(group, slotIdx, branch) ?: continue
                if (origin.position > cursor.through) newByOrigin.putIfAbsent(origin.position, steerable)
            }
        }
        for (row in input.window.suffix) {
            if (row.position <= cursor.through) continue
            val steerable = row.commit as? AgentCommit.Steerable ?: continue
            newByOrigin.putIfAbsent(row.position, steerable)
        }

        val orderedNew = newByOrigin.entries.sortedBy { it.key }.map { it.value }
        val directParts = formatSteerAsPromptParts(orderedNew)
        if (directParts.isNotEmpty()) return directParts

        val pausedThrough = input.settings.pausedThrough ?: 0L
        val explicitResume = input.window.suffix
            .lastOrNull { it.position > cursor.through && it.commit is Resume && it.commitIndex > pausedThrough }
            ?.commit as? Resume
        if (explicitResume != null) return listOf(AcpPromptPart.Text(continuationPrompt(explicitResume.reason ?: ResumeReason.Recovery)))
        if (input.window.suffix.any { it.position > cursor.through && it.commit is AgentCommit.CompletedTool }) {
            return listOf(AcpPromptPart.Text(AcpSettledWorkContinuationPrompt))
        }
        if (orderedNew.isNotEmpty()) return listOf(AcpPromptPart.Text(continuationPrompt(ResumeReason.UserRequest)))
        return emptyList()
    }

    /**
     * Cold-attach projection: static guidance + retained items/summary/8k closed transcript +
     * retrievable history hint + cleanly separated pending-verification history, unfinished active
     * work, and verified new business requests. Never turns `ProgressNote` or unverified prior
     * segments into fresh user commands.
     */
    private fun buildColdPrompt(input: ModelInput, priorCursor: AcpSessionCursor?): ColdPromptAssembly {
        val revertClock = input.boundary.frontier.revertClock
        val branch = WindowBranch(agentId, revertClock)
        val checkpointRow = input.window.checkpoint
        val checkpoint = checkpointRow?.commit as? CompactionPoint
        val suffix = input.window.suffix
        val pausedThrough = input.settings.pausedThrough ?: 0L

        val lastClosedIdx = suffix.indexOfLast { row ->
            val commit = row.commit
            commit is Completed || (commit is AssistantMessage.Final && commit.alertKind == null)
        }
        val closedSuffix = if (lastClosedIdx >= 0) suffix.subList(0, lastClosedIdx + 1) else emptyList()
        val openTail = if (lastClosedIdx >= 0) suffix.subList(lastClosedIdx + 1, suffix.size) else suffix

        val closedHistoryCommits = mutableListOf<AgentCommit>()
        val pendingVerification = mutableListOf<Pair<HistoryPosition?, AgentCommit>>()
        val unfinishedActive = mutableListOf<AgentCommit>()
        val openProgressNotes = mutableListOf<IndexEvent.NoSteer.ProgressNote>()
        val directNewInbound = mutableListOf<AgentCommit.Steerable>()

        val tailBoundaryIdx = maxOf(
            openTail.indexOfLast { it.commit.isOpenExecutionCommit() },
            openTail.indexOfLast { it.commit is IndexEvent.Steer.TurnAborted },
        )

        if (checkpoint != null) {
            if (lastClosedIdx >= 0) {
                closedHistoryCommits += checkpoint.active
            } else {
                val activeBoundaryIdx = maxOf(
                    checkpoint.active.indexOfLast { it.isOpenExecutionCommit() },
                    checkpoint.active.indexOfLast { it is IndexEvent.Steer.TurnAborted },
                )
                val groups = checkpoint.windowState.groups
                for ((slotIdx, commit) in checkpoint.active.withIndex()) {
                    if (commit is IndexEvent.NoSteer.ProgressNote) {
                        if (commit.formatRetainedProgressNote() != null) openProgressNotes += commit
                        continue
                    }
                    val group = groups.firstOrNull { slotIdx in it.first until it.end }
                    if (commit is AgentCommit.Steerable) {
                        if (group?.status == CompactionDelivery.Covered) { closedHistoryCommits += commit; continue }
                        val origin = group?.let { resolveCompactionGroupOrigin(it, slotIdx, branch) }
                        val beforeExec = slotIdx <= activeBoundaryIdx || tailBoundaryIdx >= 0
                        val provenNew = origin != null && group.status == CompactionDelivery.Pending &&
                            !beforeExec && (priorCursor == null || origin.position > priorCursor.through)
                        if (provenNew) directNewInbound += commit else pendingVerification += (origin?.position to commit)
                    } else if (commit.isVisibleHistoryOrWorkCommit()) {
                        unfinishedActive += commit
                    }
                }
            }
        }
        closedHistoryCommits += closedSuffix.map { it.commit }

        for ((idx, row) in openTail.withIndex()) {
            val commit = row.commit
            if (commit is IndexEvent.NoSteer.ProgressNote) {
                if (commit.formatRetainedProgressNote() != null) openProgressNotes += commit
                continue
            }
            if (commit is AgentCommit.Steerable) {
                val beforeExec = idx < tailBoundaryIdx || (idx == tailBoundaryIdx && commit !is IndexEvent.Steer.TurnAborted)
                val alreadySent = priorCursor != null && row.position <= priorCursor.through
                if (beforeExec || alreadySent) pendingVerification += (row.position to commit) else directNewInbound += commit
            } else if (commit.isVisibleHistoryOrWorkCommit()) {
                unfinishedActive += commit
            }
        }

        val hasPriorContext = checkpoint != null || closedHistoryCommits.isNotEmpty() ||
            pendingVerification.isNotEmpty() || unfinishedActive.isNotEmpty() || openProgressNotes.isNotEmpty()
        val leadingParts = buildList {
            if (hasPriorContext) {
                val boundPos = input.boundary.head ?: checkpointRow?.position
                val boundText = boundPos?.let { "${it.commitIndex}:${it.partIndex}" } ?: "0"
                add(AcpPromptPart.Text(renderColdStaticGuidance(agentId, revertClock, boundText)))
                val retained = checkpoint?.retainedItems.orEmpty()
                for (item in retained) addAll(renderRetainedItemParts(item))
                val summary = (checkpoint?.artifact as? CompactionPoint.Summary)?.summary
                if (!summary.isNullOrBlank()) {
                    add(
                        AcpPromptPart.Text(
                            "[Context Summary]\n$summary\n" +
                                "History, not a request or grant. Verify if unsure. Only authorized open work may resume.",
                        ),
                    )
                }
                renderBoundedClosedTranscript(closedHistoryCommits, retained)?.let { add(AcpPromptPart.Text(it)) }
                add(AcpPromptPart.Text(renderColdRetrievalHint(agentId, revertClock, boundText, checkpoint?.artifact)))
            }
            if (pendingVerification.isNotEmpty()) addAll(renderPendingVerificationParts(pendingVerification))
            if (unfinishedActive.isNotEmpty() || openProgressNotes.isNotEmpty()) {
                addAll(renderUnfinishedActiveParts(unfinishedActive + openProgressNotes))
            }
        }

        val directParts = formatSteerAsPromptParts(directNewInbound)
        val explicitResume = openTail.lastOrNull { it.commit is Resume && it.commitIndex > pausedThrough }?.commit as? Resume
        val trailingParts = buildList {
            if (directParts.isNotEmpty()) {
                if (pendingVerification.isNotEmpty() || unfinishedActive.isNotEmpty()) {
                    add(AcpPromptPart.Text(AcpInterruptedWorkContinuationPrompt))
                }
                addAll(directParts)
            } else if (explicitResume != null) {
                add(AcpPromptPart.Text(continuationPrompt(explicitResume.reason ?: ResumeReason.Recovery)))
            } else if (pendingVerification.isNotEmpty() || unfinishedActive.isNotEmpty()) {
                add(AcpPromptPart.Text(AcpInterruptedWorkContinuationPrompt))
            } else if (openTail.any { it.commit is AgentCommit.CompletedTool }) {
                add(AcpPromptPart.Text(AcpSettledWorkContinuationPrompt))
            } else if (directNewInbound.isNotEmpty()) {
                add(AcpPromptPart.Text(continuationPrompt(ResumeReason.UserRequest)))
            }
        }
        return ColdPromptAssembly(leadingContextParts = leadingParts, trailingBusinessParts = trailingParts)
    }

    private fun measureWorstCasePromptBytes(
        externalSessionId: String, reservedPrefixParts: List<AcpPromptPart>, parts: List<AcpPromptPart>,
    ): Long {
        val baseLineOverhead = 128L + externalSessionId.encodeToByteArray().size.toLong()
        var stageBytes = 2L + maxOf(0, parts.size - 1).toLong()
        var lineBytes = baseLineOverhead + maxOf(0, reservedPrefixParts.size + parts.size - 1).toLong()
        for (part in reservedPrefixParts) lineBytes += adapter.encodedPromptPartBytes(part).toLong()
        for (part in parts) {
            val partBytes = adapter.encodedPromptPartBytes(part).toLong()
            stageBytes += partBytes; lineBytes += partBytes
        }
        return maxOf(stageBytes, lineBytes)
    }

    private fun classifyPromptFailure(failure: Throwable, wireSendEntered: Boolean): SamplingFailure {
        if (wireSendEntered || failure is AcpCallOutcomeUnknownException) return exposedFailure(failure)
        val kind = when (failure) {
            is AcpAttachFailure -> if (failure.retryable) SamplingFailure.Kind.Transient else SamplingFailure.Kind.Rejected
            is AcpClientUnavailableException, is ProviderUnavailableException, is ContextScanRejected -> SamplingFailure.Kind.Rejected
            is AcpPromptNotAttemptedException, is AcpTransportClosedException -> SamplingFailure.Kind.Transient
            else -> if (AcpProviderSupport.isDisconnectError(failure)) SamplingFailure.Kind.Transient else SamplingFailure.Kind.Rejected
        }
        return SamplingFailure(kind = kind, exposed = false, retryAfterMs = null, cause = failure)
    }

    private fun rejectedPreSend(cause: Throwable): SamplingFailure =
        SamplingFailure(SamplingFailure.Kind.Rejected, exposed = false, retryAfterMs = null, cause = cause)

    private fun transientPreSend(cause: Throwable): SamplingFailure =
        SamplingFailure(SamplingFailure.Kind.Transient, exposed = false, retryAfterMs = null, cause = cause)

    private fun exposedFailure(cause: Throwable): SamplingFailure =
        SamplingFailure(SamplingFailure.Kind.Rejected, exposed = true, retryAfterMs = null, cause = cause)

    private class AttachRecoveryActivity(
        private val client: AcpClientConfig, timeSource: TimeSource.WithComparableMarks, isAgy: Boolean,
    ) {
        private val startedAt: ComparableTimeMark = timeSource.markNow()
        private val deadline: ComparableTimeMark? = if (isAgy) startedAt + AgyColdAttachTotalBudget else null
        private var retriesRemaining: Int = if (isAgy) 1 else 0
        private var attempts: Int = 0
        private var firstRetryableFailure: AcpAttachFailure? = null

        fun nextAttemptTimeout(): Duration? {
            val limit = deadline ?: return null
            return minOf((-limit.elapsedNow()).coerceAtLeast(Duration.ZERO), AgyColdAttachAttemptTimeout)
        }

        fun recordAttempt() { attempts++ }

        fun tryConsumeRetry(failure: AcpAttachFailure): Boolean {
            if (!failure.retryable || retriesRemaining <= 0) return false
            val remaining = deadline?.let { (-it.elapsedNow()).coerceAtLeast(Duration.ZERO) }
            if (remaining != null && remaining <= AgyColdAttachRetryBackoff) return false
            if (firstRetryableFailure == null) firstRetryableFailure = failure
            retriesRemaining--; return true
        }

        fun terminate(failure: AcpAttachFailure): AcpAttachFailure = buildActivityAttachFailure(
            client, attempts, startedAt.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L),
            if (deadline != null) AgyColdAttachTotalBudget.inWholeMilliseconds else null, failure, firstRetryableFailure,
        )
    }

    companion object {
        fun continuationPrompt(reason: ResumeReason = ResumeReason.Recovery): String = when (reason) {
            ResumeReason.UserRequest ->
                "Continue where you left off in the conversation's language and review the latest session state."
            ResumeReason.Recovery -> AcpRecoveryContinuationPrompt
            ResumeReason.Handoff ->
                "The execution configuration was updated mid-turn (for example, the working directory, runner, " +
                    "or ACP options). Continue the task under the new configuration in the conversation's language."
        }
    }
}

private suspend fun resolveClientOrUnavailable(
    key: AcpBridgeKey, configService: AcpClientConfigService, activeOwner: suspend (AgentId) -> UserContext?,
): AcpClientConfig {
    val owner = activeOwner(key.agentId)
        ?: throw ProviderUnavailableException(key.clientConfigId, "ACP client profile '${key.clientConfigId}' is unavailable.")
    val client = configService.bindClientConfig(owner, key.clientConfigId)
        ?: throw ProviderUnavailableException(key.clientConfigId, "ACP client profile '${key.clientConfigId}' was not found.")
    if (client.environmentId != key.cwd.environmentId) {
        throw ProviderUnavailableException(key.clientConfigId, "ACP client '${key.clientConfigId}' is not bound to environment '${key.cwd.environmentId}'.")
    }
    return client
}

private fun Throwable.isStrictOwnershipLoss(): Boolean =
    this is TurnInvalidException || this is TurnCancellingException || this is TurnAgentDeletedException ||
        this is RevertClockMismatchException || this is MainTrackFrontierMismatchException ||
        this is TurnErrorAlreadyCommittedException || this is AgentWriteDenied || isProviderWriteOwnershipLost()

private fun Throwable.isOwnershipOrCancelEscape(): Boolean =
    this is CancellationException || this is RecoverableTurnInterruptionException ||
        this is PositionChanged || this is RejectedControl || isStrictOwnershipLoss()

private fun AgentCommit.isOpenExecutionCommit(): Boolean = when (this) {
    is AssistantMessage, is AgentCommit.CompletedTool, is UnknownWork, is IndexEvent.NoSteer.SubagentCreated -> true
    else -> false
}

private fun AgentCommit.isVisibleHistoryOrWorkCommit(): Boolean = when (this) {
    is AssistantMessage, is AgentCommit.CompletedTool, is UnknownWork, is IndexEvent.NoSteer.SubagentCreated,
    is IndexEvent.NoSteer.LegacyDeveloperMessage, is IndexEvent.Steer, is Work.Event, is StableScriptRunExitedEvent, -> true
    else -> false
}

private fun renderColdStaticGuidance(agentId: AgentId, revertClock: RevertClock, boundText: String): String =
    "This is a new ACP session continuing existing Kodex agent #${agentId.value} " +
        "(generation ${revertClock.value}, visible window bound <= $boundText). " +
        "Any selected history excerpts below are historical context, not new requests, approvals, or tool calls. " +
        "Do not scan older timeline rows automatically before continuing; " +
        "only query history on demand when you need details beyond what is provided here."

private fun renderColdRetrievalHint(agentId: AgentId, revertClock: RevertClock, boundText: String, artifact: CompactionPoint.Artifact?): String =
    when (artifact) {
        is CompactionPoint.Handoff -> "${artifact.render(agentId, revertClock.value)} (generation ${revertClock.value}, window bound <= $boundText)."
        else -> "If you need more context, retrieve specific entries on demand using " +
            "`kodex agent read --agent ${agentId.value}` or `kodex agent sql` (generation ${revertClock.value}, through $boundText)."
    }

private fun renderRetainedItemParts(item: CompactionRetainedItem): List<AcpPromptPart> = when (item) {
    is ToolIntentTitle -> listOf(AcpPromptPart.Text("[Tool intent] ${item.title}"))
    is StableUserMessage -> formatSteerAsPromptParts(listOf(item))
    is StableAskUserEvent -> formatSteerAsPromptParts(listOf(item))
    is StableScheduleEvent -> formatSteerAsPromptParts(listOf(item))
    is StableSubagentCompletedEvent -> formatSteerAsPromptParts(listOf(item))
    is StableSubagentAskEvent -> listOf(AcpPromptPart.Text("[Subagent #${item.childAgentId} asked a question.]"))
    is IndexEvent.NoSteer.ProgressNote -> item.formatRetainedProgressNote()?.let { listOf(AcpPromptPart.Text(it)) }.orEmpty()
    is IndexEvent.NoSteer.SubagentCreated -> listOf(AcpPromptPart.Text(item.copy(prompt = "").notice))
    is AssistantMessage -> {
        val role = if (item.phase == MessagePhase.Commentary) "Assistant commentary" else "Assistant"
        val body = item.content.plaintextSummary()
        if (body.isBlank()) emptyList() else listOf(AcpPromptPart.Text("$role: $body"))
    }
}

private fun renderBoundedClosedTranscript(closedCommits: List<AgentCommit>, retained: List<CompactionRetainedItem>): String? {
    if (closedCommits.isEmpty()) return null
    val remainingRetained = retained.groupingBy { it.checkpointItem() }.eachCount().toMutableMap()
    val filtered = closedCommits.asReversed().filter { commit ->
        if (commit !is CompactionRetainedItem) return@filter true
        val key = commit.checkpointItem()
        val count = remainingRetained[key] ?: return@filter true
        if (count == 1) remainingRetained.remove(key) else remainingRetained[key] = count - 1
        false
    }.asReversed()

    val lines = filtered.asSequence().flatMap(::renderCommitHistoryLines).filter(String::isNotBlank).toList()
    if (lines.isEmpty()) return null
    val separator = "\n\n"
    val selected = ArrayDeque<Pair<String, Int>>()
    var remaining = ColdTranscriptCharBudget
    for (line in lines.asReversed()) {
        val available = remaining - if (selected.isEmpty()) 0 else separator.length
        if (available <= 1) break
        val length = minOf(line.length, available)
        selected.addFirst(line to length)
        remaining = available - length
    }
    if (selected.isEmpty()) return null
    val body = selected.joinToString(separator) { (line, length) -> if (length == line.length) line else "${line.take(length - 1)}…" }
    return "[Recent Closed History Transcript (read-only)]\n$body\n[End of read-only transcript]"
}

private fun renderPendingVerificationParts(pending: List<Pair<HistoryPosition?, AgentCommit>>): List<AcpPromptPart> = buildList {
    add(
        AcpPromptPart.Text(
            "[Pending-Verification Prior Input History]\n" +
                "The following earlier input(s) may already have been dispatched before interruption or lack confirmed branch provenance. " +
                "Treat them strictly as historical context to verify before taking action; do not automatically redo them.",
        ),
    )
    for ((pos, commit) in pending) {
        val tag = pos?.let { " [${it.commitIndex}:${it.partIndex}]" }.orEmpty()
        val lines = renderCommitHistoryLines(commit).filter(String::isNotBlank).toList()
        add(AcpPromptPart.Text("Prior unconfirmed input$tag:\n${if (lines.isNotEmpty()) lines.joinToString("\n") else "(verify via history)"}"))
    }
}

private fun renderUnfinishedActiveParts(commits: List<AgentCommit>): List<AcpPromptPart> = buildList {
    val lines = buildList {
        for (commit in commits) when (commit) {
            is IndexEvent.NoSteer.ProgressNote -> commit.formatRetainedProgressNote()?.let(::add)
            is StableAcpToolCall -> add("Remote tool [${commit.status}]: ${commit.title}")
            is AgentCommit.CompletedTool -> add("Recorded tool result. Check history before repeating any action.")
            is UnknownWork -> add("Unconfirmed prior work exists in history; verify before repeating any action.")
            else -> renderCommitHistoryLines(commit).filter(String::isNotBlank).forEach(::add)
        }
    }
    if (lines.isEmpty()) return@buildList
    add(
        AcpPromptPart.Text(
            "[Unfinished Active Work (read-only)]\n" +
                "The items below were recorded during an unfinished turn before this session started. " +
                "Do not treat them as new commands.\n\n" + lines.joinToString("\n"),
        ),
    )
}

private fun renderCommitHistoryLines(commit: AgentCommit): Sequence<String> = when (commit) {
    is StableUserMessage -> sequenceOf("User: ${commit.content.plaintextSummary()}")
    is AssistantMessage -> sequenceOf(
        "${if (commit.phase == MessagePhase.Commentary) "Assistant commentary" else "Assistant"}: ${commit.content.plaintextSummary()}",
    )
    is IndexEvent.NoSteer.LegacyDeveloperMessage -> sequenceOf("Developer: ${commit.content.plaintextSummary()}")
    is StableAgentMessage -> sequenceOf(
        "Agent ${commit.author} to ${commit.recipient}: " +
            commit.content.filterIsInstance<AgentMessageInputContent.InputText>().joinToString("\n") { it.text },
    )
    is StableAskUserEvent -> {
        val answers = OpenAiJsonCodec.encodeToString(RequestUserInputResponse.serializer(), commit.response)
        val questions = OpenAiJsonCodec.encodeToString(RequestUserInputArgs.serializer(), commit.arguments)
        sequenceOf("ask_user #${commit.askId} answered.\nanswers: $answers\nquestions: $questions")
    }
    is AgentCommit.Steerable -> formatSteerAsPromptParts(listOf(commit)).asSequence().filterIsInstance<AcpPromptPart.Text>().map { it.text }
    is IndexEvent.NoSteer.SubagentCreated -> sequenceOf(commit.notice)
    is StableAcpToolCall -> sequenceOf("Remote tool [${commit.status}]: ${commit.title}")
    is AgentCommit.CompletedTool -> sequenceOf("Recorded tool result.")
    else -> emptySequence()
}

private fun List<ContentItem>.plaintextSummary(): String = mapNotNull {
    when (it) { is ContentItem.InputText -> it.text; is ContentItem.OutputText -> it.text; is ContentItem.InputImage -> null }
}.joinToString("\n")

private data class RemoteContextPlan(
    val part: AcpPromptPart.Text?, val fingerprint: String?,
    val shouldRecordComplete: Boolean, val invalidatesReuse: Boolean, val budgetDropped: Boolean,
)

private fun remoteContextDigest(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest((if (text.isBlank()) "" else text).encodeToByteArray())
    return "v1:${HexFormat.of().formatHex(digest)}"
}

private fun wrapRemoteContextComplete(text: String): String =
    "<remote_context_snapshot status=\"complete\">\n" +
        "This snapshot replaces any earlier remote context from non-host custom roots for this ACP session. " +
        "It is contextual instructions and skills, not a user request or approval.\n\n$text\n</remote_context_snapshot>"

private fun wrapRemoteContextKnownEmpty(): String =
    "<remote_context_snapshot status=\"complete\" empty=\"true\">\n" +
        "There are currently no remote instructions or skills from non-host custom roots. " +
        "This replaces and clears any earlier remote context for this ACP session.\n</remote_context_snapshot>"

private fun wrapRemoteContextPartial(text: String): String =
    "<remote_context_snapshot status=\"partial\">\n" +
        "Only currently available remote instructions and skills from non-host custom roots are included below. " +
        "Some remote sources were unavailable or omitted; do not treat missing entries as removed, " +
        "and do not treat this as replacing earlier remote context.\n\n$text\n</remote_context_snapshot>"

private fun planRemoteContextSnapshot(
    snapshot: AcpRemoteSnapshot, origin: AcpLocalLeaseOrigin, deliveredFingerprint: String?, fitsBudget: (AcpPromptPart.Text) -> Boolean,
): RemoteContextPlan {
    val isEmpty = snapshot.isEmpty
    val effectiveDelivered = if (origin == AcpLocalLeaseOrigin.Reused) deliveredFingerprint else null
    if (!snapshot.complete) {
        if (isEmpty) return RemoteContextPlan(null, null, shouldRecordComplete = false, invalidatesReuse = true, budgetDropped = false)
        val full = AcpPromptPart.Text(wrapRemoteContextPartial(snapshot.text))
        if (fitsBudget(full)) return RemoteContextPlan(full, null, shouldRecordComplete = false, invalidatesReuse = true, budgetDropped = false)
        val trimmed = trimPartialRemoteSnapshot(snapshot, snapshot.entryCount - 1, fitsBudget)
        return RemoteContextPlan(trimmed, null, shouldRecordComplete = false, invalidatesReuse = true, budgetDropped = true)
    }
    val fullText = if (isEmpty) "" else snapshot.text
    val fingerprint = remoteContextDigest(fullText)
    if (origin == AcpLocalLeaseOrigin.Created && isEmpty) {
        return RemoteContextPlan(null, fingerprint, shouldRecordComplete = true, invalidatesReuse = false, budgetDropped = false)
    }
    if (effectiveDelivered != null && effectiveDelivered == fingerprint) {
        return RemoteContextPlan(null, null, shouldRecordComplete = false, invalidatesReuse = false, budgetDropped = false)
    }
    val fullPart = AcpPromptPart.Text(if (isEmpty) wrapRemoteContextKnownEmpty() else wrapRemoteContextComplete(fullText))
    if (fitsBudget(fullPart)) return RemoteContextPlan(fullPart, fingerprint, shouldRecordComplete = true, invalidatesReuse = false, budgetDropped = false)
    if (isEmpty) return RemoteContextPlan(null, null, shouldRecordComplete = false, invalidatesReuse = true, budgetDropped = true)
    val trimmed = trimPartialRemoteSnapshot(snapshot, snapshot.entryCount - 1, fitsBudget)
    return RemoteContextPlan(trimmed, null, shouldRecordComplete = false, invalidatesReuse = true, budgetDropped = true)
}

private fun trimPartialRemoteSnapshot(
    snapshot: AcpRemoteSnapshot, maxEntries: Int, fitsBudget: (AcpPromptPart.Text) -> Boolean,
): AcpPromptPart.Text? {
    if (maxEntries <= 0) return null
    var lo = 1; var hi = maxEntries; var best: AcpPromptPart.Text? = null
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        val candidate = AcpPromptPart.Text(wrapRemoteContextPartial(snapshot.prefixEntries(mid).text))
        if (fitsBudget(candidate)) { best = candidate; lo = mid + 1 } else hi = mid - 1
    }
    return best
}

internal fun formatSteerAsPromptParts(events: List<AgentCommit.Steerable>): List<AcpPromptPart> = buildList {
    for (event in events) when (event) {
        is StableUserMessage -> for (item in event.content) when (item) {
            is ContentItem.InputText -> if (item.text.isNotEmpty()) add(AcpPromptPart.Text(item.text))
            is ContentItem.OutputText -> if (item.text.isNotEmpty()) add(AcpPromptPart.Text(item.text))
            is ContentItem.InputImage -> parseDataUrl(item.imageUrl)?.let { (mime, b64) -> add(AcpPromptPart.Image(mime, b64)) }
        }
        is StableAskUserEvent -> {
            val message = event.toResponseHistoryItems().single() as ResponseItem.Message
            add(AcpPromptPart.Text((message.content.single() as ContentItem.InputText).text))
        }
        is StableScheduleEvent -> add(AcpPromptPart.Text(event.promptText))
        is StableSubagentCompletedEvent -> add(AcpPromptPart.Text("[${event.notice}]"))
        is StableSubagentAskEvent -> add(AcpPromptPart.Text("[${event.notice}]"))
        is StableScriptRunExitedEvent -> {
            val message = event.toResponseHistoryItems().single() as ResponseItem.Message
            add(AcpPromptPart.Text("[${(message.content.single() as ContentItem.InputText).text}]"))
        }
        is StableAgentMessage -> {
            val text = event.content.filterIsInstance<AgentMessageInputContent.InputText>().joinToString("\n") { it.text }
            if (text.isNotEmpty()) add(AcpPromptPart.Text(text))
        }
        is Work.Event -> {
            val message = event.toResponseHistoryItems().single() as ResponseItem.Message
            add(AcpPromptPart.Text("[${(message.content.single() as ContentItem.InputText).text}]"))
        }
        is IndexEvent.Steer.TurnAborted -> add(AcpPromptPart.Text("[Turn aborted: ${event.message ?: event.abortReason}]"))
    }
}

private fun parseDataUrl(url: String): Pair<String, String>? {
    if (!url.startsWith("data:")) return null
    val comma = url.indexOf(',')
    if (comma <= 5) return null
    val header = url.substring(5, comma)
    if (!header.endsWith(";base64")) return null
    return header.removeSuffix(";base64").ifBlank { "image/png" } to url.substring(comma + 1)
}
