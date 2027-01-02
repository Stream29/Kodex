package io.github.stream29.kodex.provider.llm.acp

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpLaunchKey
import io.github.stream29.kodex.acp.backend.AcpLocalCallClient
import io.github.stream29.kodex.acp.backend.AcpLocalCallEventAssembler
import io.github.stream29.kodex.acp.backend.projectionHash
import io.github.stream29.kodex.acp.contract.*
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.AcpCallBinding
import io.github.stream29.kodex.env.protocol.AcpCallIdentity
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireMode
import io.github.stream29.kodex.env.protocol.AcpLocalAcquireOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalCallEvent
import io.github.stream29.kodex.env.protocol.AcpLocalCancelStatus
import io.github.stream29.kodex.env.protocol.AcpLocalConfigOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalLeaseOrigin
import io.github.stream29.kodex.env.protocol.AcpLocalStageOutcome
import io.github.stream29.kodex.env.protocol.AcpLocalTarget
import io.github.stream29.kodex.env.protocol.AcpStreamMaxLineBytes
import io.github.stream29.kodex.env.protocol.MaxAcpLocalCancelWriteMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalOperationTimeoutMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalStagePayloadBytes
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import java.util.UUID
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.*

private val AdapterLogger = KotlinLogging.logger {}
private const val AdapterCancelTotalBudgetMs = CancelTotalBudgetMs
private const val AdapterCancelWriteTimeoutMs = MaxAcpLocalCancelWriteMillis
private const val AdapterCancelNotReadyRetryMs = 25L
private const val LostAuthorizeProbeTimeoutMs = MaxAcpLocalCancelWriteMillis
private const val WorstCasePromptRpcId: Int = Int.MAX_VALUE
private const val DefaultMaxTrackedAttachments: Int = 4_096
private val AdapterFastCancelBackoffMs = longArrayOf(0L, 100L, 600L, 1_800L)
private val AdapterSteadyCancelBackoffMs = longArrayOf(0L, 1_200L, 3_500L)

internal data class AcpAttachmentKey(
    val agentId: AgentId,
    val environmentId: String,
    val connectionGeneration: Long,
    val invocationId: String,
    val bridgeId: String,
    val clientId: String,
    val cwd: String,
    val launchHash: String,
    val externalSessionId: String,
    val attachmentGeneration: Long,
) {
    fun matches(binding: AcpCallBinding): Boolean =
        agentId == binding.call.agentId && environmentId == binding.call.environmentId.value &&
            connectionGeneration == binding.call.generation.value && invocationId == binding.call.invocationId &&
            bridgeId == binding.call.bridgeId && clientId == binding.call.clientId && cwd == binding.call.cwd &&
            externalSessionId == binding.externalSessionId && attachmentGeneration == binding.attachmentGeneration
}

/** Bounded in-memory remote-context fingerprints per attachment; never persisted. */
internal class AcpRemoteContextRegistry(private val maxEntries: Int = DefaultMaxTrackedAttachments) {
    private val lock = Any()
    private val delivered = object : LinkedHashMap<AcpAttachmentKey, String>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<AcpAttachmentKey, String>?): Boolean =
            size > maxEntries
    }

    fun get(key: AcpAttachmentKey): String? = synchronized(lock) { delivered[key] }
    fun recordDelivered(key: AcpAttachmentKey, fingerprint: String) {
        synchronized(lock) {
            delivered.keys.removeIf { it.agentId == key.agentId && it != key }
            delivered[key] = fingerprint
        }
    }
    fun invalidate(key: AcpAttachmentKey) { synchronized(lock) { delivered.remove(key) } }
    fun invalidate(binding: AcpCallBinding) { synchronized(lock) { delivered.keys.removeIf { it.matches(binding) } } }
    fun invalidateAgent(agentId: AgentId) { synchronized(lock) { delivered.keys.removeIf { it.agentId == agentId } } }
}

internal val DefaultAcpRemoteContextRegistry: AcpRemoteContextRegistry = AcpRemoteContextRegistry()

/**
 * Narrow caller authority gate enforced before remote ACP mutations on one [HeldLocalAcpSession].
 * [consumeCursorBeforeFirstMutation] runs at most once per call before the first remote write
 * (`Configure`, `Prompt`, or `Compact`) to verify authority and conditionally consume `K`.
 */
internal interface AcpCallMutationAuthority {
    suspend fun verifyAuthority(binding: AcpCallBinding, step: AcpWriteStep)
    suspend fun consumeCursorBeforeFirstMutation(binding: AcpCallBinding, step: AcpWriteStep)
}

/** Raised when a remote ACP step's outcome cannot be proven; forbids re-authorization, hot reuse, and ledger clear. */
internal class AcpCallOutcomeUnknownException(
    val call: AcpCallIdentity,
    val step: AcpWriteStep,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Result of one native ACP `/compact` attempt on a held Daemon attachment.
 * Only [CompletedEndTurn] from this exact call with clean `end_turn` and verified authority permits restoring `K`.
 */
internal sealed interface AcpNativeCompactOutcome {
    val wireSendEntered: Boolean
    val canRestoreCursor: Boolean get() = this is CompletedEndTurn
    val canClearSettledCall: Boolean get() = this !is Unconfirmed

    data class CompletedEndTurn(val binding: AcpCallBinding, val result: AcpV1PromptResult) : AcpNativeCompactOutcome {
        init {
            require(result.stopReason == "end_turn") {
                "CompletedEndTurn requires stopReason == 'end_turn' (got '${result.stopReason}')."
            }
        }
        override val wireSendEntered: Boolean = true
    }

    data class NotSent(val stage: String, val reason: String) : AcpNativeCompactOutcome {
        override val wireSendEntered: Boolean = false
    }

    data class Rejected(
        val reason: String,
        val rpcFailure: AcpRpcException? = null,
        val stopReason: String? = null,
        val cancelWritesEntered: Int = 0,
        val dirtyCancelExit: Boolean = false,
    ) : AcpNativeCompactOutcome {
        override val wireSendEntered: Boolean = true
    }

    data class Unconfirmed(val reason: String, val cause: Throwable? = null) : AcpNativeCompactOutcome {
        override val wireSendEntered: Boolean = true
    }
}

/** Held call lease bound to one original [AcpCallPin] and an in-memory monotonic [AcpWriteStep] sequence. */
internal class HeldLocalAcpSession(
    val binding: AcpCallBinding,
    val client: AcpClientConfig,
    val origin: AcpLocalLeaseOrigin,
    configOptions: List<AcpConfigOption>,
    configRev: Long,
    nativeCompact: Boolean,
) {
    private val stepLock = Any()
    private var nextStepIndex: Long = 0L
    private var inFlightStep: AcpWriteStep? = null
    private var terminalStep: AcpWriteStep? = null
    private var stepsSealed: Boolean = false

    val call: AcpCallIdentity get() = binding.call
    val pin: AcpCallPin get() = binding.call.pin

    @Volatile var configOptions: List<AcpConfigOption> = configOptions
    @Volatile var configRev: Long = configRev
    @Volatile var nativeCompact: Boolean = nativeCompact
    @Volatile var cursorConsumed: Boolean = false; private set
    @Volatile var remoteConfigMutated: Boolean = false; private set
    @Volatile var dirty: Boolean = false; private set
    @Volatile var remoteOutcomeUnknown: Boolean = false; private set
    @Volatile var retired: Boolean = false; private set

    val launchHash: String = AcpLaunchKey(client.environmentId, client.command, client.args).projectionHash()
    val attachmentKey: AcpAttachmentKey = AcpAttachmentKey(
        call.agentId, call.environmentId.value, call.generation.value, call.invocationId, call.bridgeId,
        call.clientId, call.cwd, launchHash, binding.externalSessionId, binding.attachmentGeneration,
    )

    val hasInFlightStep: Boolean get() = synchronized(stepLock) { inFlightStep != null }
    val shouldRetireOnAbort: Boolean
        get() = dirty || remoteOutcomeUnknown || remoteConfigMutated || cursorConsumed ||
            origin == AcpLocalLeaseOrigin.Created
    val canClearSettledCall: Boolean get() = !remoteOutcomeUnknown && !hasInFlightStep
    val doNotReattachSameSession: Boolean get() = dirty || remoteOutcomeUnknown || retired

    internal fun markCursorConsumed() { synchronized(stepLock) { cursorConsumed = true } }
    internal fun markRemoteConfigMutated() { remoteConfigMutated = true }
    internal fun sealSteps() { synchronized(stepLock) { stepsSealed = true } }
    internal fun markDirty() { synchronized(stepLock) { dirty = true; stepsSealed = true } }
    internal fun markUnknownRemoteOutcome() { synchronized(stepLock) { dirty = true; remoteOutcomeUnknown = true; stepsSealed = true } }
    internal fun markRetired() { synchronized(stepLock) { dirty = true; retired = true; stepsSealed = true } }

    internal fun requireStepOpen(): Long = synchronized(stepLock) {
        check(!stepsSealed && !dirty && !retired && !remoteOutcomeUnknown && inFlightStep == null && terminalStep == null) {
            "ACP call '${call.callId.value}' is closed, dirty, retired, or already has an active/terminal step."
        }
        nextStepIndex
    }

    internal fun previewConfigureStep(configId: String, value: String): AcpWriteStep = synchronized(stepLock) {
        val index = requireStepOpen()
        check(index < Long.MAX_VALUE) { "ACP write step index exhausted for call '${call.callId.value}'." }
        AcpWriteStep(index, AcpWriteKind.Configure, acpConfigWriteStepSha256(binding.externalSessionId, configId, value))
    }

    internal fun beginConfigureStep(step: AcpWriteStep) {
        synchronized(stepLock) {
            val expected = requireStepOpen()
            check(step.kind == AcpWriteKind.Configure && step.index == expected && step.matchesPurpose(pin)) {
                "Invalid ACP configure step ${step.index} (expected $expected) for call '${call.callId.value}'."
            }
            inFlightStep = step
        }
    }

    internal fun finishConfigureStep(step: AcpWriteStep, consumedOnRemote: Boolean) {
        synchronized(stepLock) {
            if (inFlightStep == step) inFlightStep = null
            if (consumedOnRemote && !stepsSealed) nextStepIndex += 1L else stepsSealed = true
        }
    }

    internal fun validateStagedPromptStep(
        expectedStageId: String,
        staged: AcpLocalStageOutcome.Staged,
        rawLineBytes: Int,
        rawDigest: String,
    ): AcpWriteStep = synchronized(stepLock) {
        val expectedIndex = requireStepOpen()
        val step = staged.step
        require(pin.compactCommandId == null) { "Prompt step is forbidden on a compact-pinned ACP call." }
        require(staged.stageId == expectedStageId) { "Staged ACP stageId '${staged.stageId}' != '$expectedStageId'." }
        require(step.kind == AcpWriteKind.Prompt && step.matchesPurpose(pin)) { "Staged step kind '${step.kind}' mismatches call pin." }
        require(step.index == expectedIndex) { "Staged step index ${step.index} != expected $expectedIndex." }
        require(staged.lineBytes in rawLineBytes..AcpStreamMaxLineBytes) {
            "Staged lineBytes=${staged.lineBytes} is inconsistent with rawLineBytes=$rawLineBytes."
        }
        if (staged.lineBytes == rawLineBytes) {
            require(step.contentSha256 == rawDigest) { "Staged ACP prompt digest mismatch without daemon prefix." }
        }
        step
    }

    internal fun previewCompactStep(): AcpWriteStep = synchronized(stepLock) {
        val index = requireStepOpen()
        require(pin.compactCommandId != null) { "Native /compact step requires a non-null compactCommandId pin." }
        AcpWriteStep(index, AcpWriteKind.Compact, acpCompactWriteStepSha256(binding.externalSessionId))
    }

    internal fun beginTerminalStep(step: AcpWriteStep) {
        synchronized(stepLock) {
            val expected = requireStepOpen()
            check(step.kind != AcpWriteKind.Configure && step.index == expected && step.matchesPurpose(pin)) {
                "Invalid ACP terminal step ${step.index}/${step.kind} (expected $expected) for call '${call.callId.value}'."
            }
            inFlightStep = step
            terminalStep = step
            stepsSealed = true
        }
    }

    internal fun finishTerminalStep(step: AcpWriteStep, unknownOutcome: Boolean) {
        synchronized(stepLock) {
            if (inFlightStep == step) inFlightStep = null
            stepsSealed = true
            if (unknownOutcome) {
                dirty = true
                remoteOutcomeUnknown = true
            }
        }
    }

    fun knownConfigValue(id: String): String? =
        configOptions.lastOrNull { it.id == id }?.currentValue?.takeIf(String::isNotBlank)

    fun toAttachResult(acquired: AcpLocalAcquireOutcome.Acquired): AcpAttachResult = when (acquired.origin) {
        AcpLocalLeaseOrigin.Reused -> AcpAttachResult.Reused(acquired.binding.externalSessionId, configOptions, acquired.systemPromptDelivery)
        AcpLocalLeaseOrigin.Restored -> AcpAttachResult.Resumed(acquired.binding.externalSessionId, configOptions, acquired.systemPromptDelivery)
        AcpLocalLeaseOrigin.Created -> AcpAttachResult.Created(acquired.binding.externalSessionId, configOptions, acquired.systemPromptDelivery)
    }
}

/**
 * Thin Worker-side adapter bridging stateless [AcpLocalCallClient] operations to ACP execution
 * without retaining process ownership, raw byte streams, or durable dispatch ledgers.
 */
internal class DaemonAcpCallAdapter(
    private val client: AcpLocalCallClient,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val remoteContextRegistry: AcpRemoteContextRegistry = DefaultAcpRemoteContextRegistry,
) {
    private sealed interface TerminalStepResult {
        data class NotSent(val stage: String, val reason: String) : TerminalStepResult
        data class Completed(
            val result: AcpV1PromptResult,
            val preemptionWon: Boolean,
            val cancelWritesEntered: Int,
            val dirtyCancelExit: Boolean,
            val quarantined: Boolean,
        ) : TerminalStepResult
        data class PeerRejected(
            val stage: String,
            val message: String,
            val rpc: AcpRpcException,
            val cancelWritesEntered: Int,
            val dirtyCancelExit: Boolean,
        ) : TerminalStepResult
        data class TimedOut(val quarantined: Boolean) : TerminalStepResult
        data class Unknown(val reason: String, val cause: Throwable?) : TerminalStepResult
    }

    suspend fun acquire(target: AcpLocalTarget, mode: AcpLocalAcquireMode): AcpLocalAcquireOutcome {
        val outcome = client.acquire(target, mode)
        if (outcome is AcpLocalAcquireOutcome.Acquired && outcome.binding.call != target.call) {
            withContext(NonCancellable) {
                runCatching { client.release(outcome.binding.call, outcome.binding.attachmentGeneration, retireAfterUse = true) }
                    .onFailure { if (it is CancellationException) throw it }
            }
            return AcpLocalAcquireOutcome.Stale
        }
        return outcome
    }

    suspend fun lookupLiveBinding(
        agentId: AgentId,
        envId: String,
        generation: Long,
        clientId: String,
        cwd: String,
        launchHash: String,
        externalSessionId: String?,
        pin: AcpCallPin,
    ): Pair<AcpCallIdentity, AcpCallBinding>? {
        val found = client.lookupLiveBinding(
            agentId, envId, generation, clientId, cwd, launchHash, externalSessionId, pin,
        ) ?: return null
        val (call, binding) = found
        val matches = binding.call == call && call.pin == pin && call.agentId == agentId &&
            call.environmentId.value == envId && call.generation.value == generation &&
            call.clientId == clientId && call.cwd == cwd &&
            (externalSessionId == null || binding.externalSessionId == externalSessionId)
        return found.takeIf { matches }
    }

    suspend fun publishConfig(held: HeldLocalAcpSession) {
        if (held.configRev <= 0L) return
        runCatching {
            client.publishConfigProjection(held.binding, held.launchHash, held.configRev, held.configOptions)
        }.onFailure { failure ->
            if (failure is CancellationException) throw failure
            AdapterLogger.debug(failure) { "Could not publish ACP config projection." }
        }
    }

    /**
     * Applies the ordered config plan sequentially over [held], consuming `K` once before the first
     * remote `Configure` write, enforcing monotonic [AcpWriteStep] + [acpConfigWriteStepSha256],
     * verifying item-by-item fresh echo, and retiring as unknown on any lost reply or stale/disconnect.
     */
    suspend fun applyConfigPlan(
        held: HeldLocalAcpSession,
        operation: String,
        configOverrides: Map<String, String>,
        frozenDefaultModel: String?,
        includeDefaults: Boolean,
        includeAgyFixedMode: Boolean,
        isAgy: Boolean,
        requireActiveModelAtEnd: Boolean,
        authority: AcpCallMutationAuthority,
        writeTimeoutMs: Long = LiveConfigWriteTimeoutMs,
        beforeWrite: suspend () -> Unit = {},
        afterWriteCheck: () -> Unit = {},
        isEnvStillOnline: () -> Boolean = { true },
    ): Boolean {
        held.requireStepOpen()
        val boundedTimeoutMs = writeTimeoutMs.coerceIn(1L, MaxAcpLocalOperationTimeoutMillis)
        val entries = AcpProviderSupport.buildConfigPlan(
            held.client, configOverrides, frozenDefaultModel, includeDefaults, includeAgyFixedMode, isAgy,
        )
        val modelEntry = entries.firstOrNull { it.id == "model" }
        val ordered = if (isAgy) {
            entries.sortedBy { when (it.id) { "model" -> 0; "thought_level" -> 1; "mode" -> 3; else -> 2 } }
        } else entries
        var wroteOption = false
        var verifiedModelForDependents = false
        val freshEchoedValues = linkedMapOf<String, String>()

        suspend fun failAndRetire(dirty: Boolean, unknownOutcome: Boolean, failure: Throwable): Nothing {
            if (dirty || unknownOutcome || held.remoteConfigMutated || held.cursorConsumed) {
                retireAttachment(held, unknownOutcome = unknownOutcome, primaryFailure = failure)
            }
            throw failure
        }

        suspend fun rejectOption(
            source: AcpConfigOptionSource,
            cfgId: String,
            target: String,
            observed: String?,
            choices: List<String>,
            detail: String,
            dirty: Boolean,
            rpcCause: AcpRpcException? = null,
        ): Nothing = failAndRetire(
            dirty = dirty,
            unknownOutcome = false,
            failure = buildConfigOptionRejection(operation, held.client, source, cfgId, target, observed, choices, detail, rpcCause = rpcCause),
        )

        suspend fun failUnknownConfig(step: AcpWriteStep, cfgId: String, online: Boolean, onlineDetail: String, offlineDetail: String): Nothing {
            held.finishConfigureStep(step, consumedOnRemote = false)
            held.markRemoteConfigMutated()
            val failure: Throwable = if (online) {
                buildAttachFailure(operation, "config_option:$cfgId", held.client, onlineDetail, retryable = false)
            } else {
                RecoverableTurnInterruptionException(offlineDetail)
            }
            retireAttachment(held, unknownOutcome = true, primaryFailure = failure)
            currentCoroutineContext().ensureActive()
            throw failure
        }

        fun choicesFor(cfgId: String): List<String> =
            held.configOptions.lastOrNull { it.id == cfgId }?.validChoiceValues().orEmpty()

        for (entry in ordered) {
            val cfgId = entry.id; val targetValue = entry.value; val source = entry.source
            val mustFail = entry.required(isAgy)
            val availableChoices = choicesFor(cfgId)
            val observedValue = held.knownConfigValue(cfgId)

            if (source != AcpConfigOptionSource.AgyFixedMode) {
                if (targetValue.isBlank()) {
                    if (mustFail) rejectOption(source, cfgId, targetValue, observedValue, availableChoices,
                        "Target value for ACP config option '$cfgId' must not be blank.", held.remoteConfigMutated)
                    continue
                }
                if (entry.unavailable(isAgy, availableChoices)) {
                    if (mustFail) rejectOption(source, cfgId, targetValue, observedValue, availableChoices,
                        "Target value '$targetValue' for ACP config option '$cfgId' is not in available choices.", held.remoteConfigMutated)
                    warnRedacted("Ignoring unavailable ${source.label} '$cfgId'='$targetValue' for client '${held.client.id}'.")
                    continue
                }
            }
            if (observedValue == targetValue) continue
            if (isAgy && cfgId != "model" && cfgId != "mode" && !verifiedModelForDependents) {
                try {
                    requireAgyActiveModelReady(held.client, held.binding.externalSessionId, held.configOptions, modelEntry?.value, modelEntry?.source, operation)
                } catch (failure: Throwable) { failAndRetire(dirty = true, unknownOutcome = false, failure = failure) }
                verifiedModelForDependents = true
            }

            val step = held.previewConfigureStep(cfgId, targetValue)
            try {
                ensureAuthorizedForMutation(held, step, authority) { beforeWrite(); currentCoroutineContext().ensureActive(); afterWriteCheck(); true }
            } catch (failure: Throwable) {
                failAndRetire(dirty = held.remoteConfigMutated || held.cursorConsumed, unknownOutcome = false, failure = failure)
            }

            val opId = UUID.randomUUID().toString()
            val deadline = timeSource.markNow() + boundedTimeoutMs.milliseconds
            held.beginConfigureStep(step)
            var timedOutOnline = false
            val writeResult: AcpLocalConfigOutcome? = try {
                val remaining = remainingMillis(deadline)
                if (remaining <= 0L) { timedOutOnline = isEnvStillOnline(); null } else {
                    withTimeoutOrNull(remaining) { client.writeConfig(held.binding, opId, cfgId, targetValue, step, remaining) }
                        .also { if (it == null) timedOutOnline = isEnvStillOnline() }
                }
            } catch (failure: Throwable) {
                held.markRemoteConfigMutated()
                held.finishConfigureStep(step, consumedOnRemote = false)
                retireAttachment(held, unknownOutcome = true, primaryFailure = failure)
                throw failure
            }

            if (writeResult == null) {
                failUnknownConfig(step, cfgId, timedOutOnline && isEnvStillOnline(),
                    "timed out waiting for config option '$cfgId' write after $boundedTimeoutMs ms",
                    "ACP disconnected during config option '$cfgId' write.")
            }

            when (writeResult) {
                is AcpLocalConfigOutcome.Succeeded -> {
                    held.finishConfigureStep(step, consumedOnRemote = true)
                    held.markRemoteConfigMutated()
                    held.configOptions = writeResult.options
                    held.configRev = maxOf(held.configRev, writeResult.configRev)
                    publishConfig(held)
                    try { afterWriteCheck() } catch (failure: Throwable) { failAndRetire(dirty = true, unknownOutcome = false, failure = failure) }
                    wroteOption = true
                    val freshObserved = writeResult.freshObservedValue?.takeIf(String::isNotBlank)
                    val snapshotValue = held.knownConfigValue(cfgId)
                    if (mustFail) {
                        val latestChoices = choicesFor(cfgId)
                        if (freshObserved == null) rejectOption(source, cfgId, targetValue, null, latestChoices,
                            "ACP session did not return a fresh echo for config option '$cfgId': expected '$targetValue', observed '<none>'.", dirty = true)
                        if (freshObserved != targetValue) rejectOption(source, cfgId, targetValue, freshObserved, latestChoices,
                            "ACP session did not apply config option '$cfgId': expected '$targetValue', observed '$freshObserved'.", dirty = true)
                        if (held.configOptions.isNotEmpty() && snapshotValue != targetValue) rejectOption(source, cfgId, targetValue, snapshotValue, latestChoices,
                            "ACP session options snapshot did not confirm config option '$cfgId': expected '$targetValue', observed '${snapshotValue ?: "<none>"}'.", dirty = true)
                        freshEchoedValues[cfgId] = freshObserved
                    } else if (freshObserved == null || freshObserved != targetValue) {
                        warnRedacted("ACP optional ${source.label} '$cfgId' did not confirm target '$targetValue' (observed='${freshObserved ?: "<none>"}') for client '${held.client.id}'.")
                    }
                }
                is AcpLocalConfigOutcome.Rejected -> {
                    if (writeResult.stage != "set_config_option" || writeResult.rpcCode.isNullOrBlank()) {
                        failUnknownConfig(step, cfgId, isEnvStillOnline(),
                            "config option '$cfgId' write outcome unknown (${writeResult.stage}): ${redactMcpDiagnostic(writeResult.message).withoutNul()}",
                            "ACP disconnected during config option '$cfgId' write (${writeResult.stage}).")
                    }
                    held.finishConfigureStep(step, consumedOnRemote = true)
                    val rpcEx = AcpRpcException(writeResult.rpcCode.orEmpty(), writeResult.message)
                    if (isAgy && cfgId == "model") {
                        val latestCatalog = listModels(held.configOptions)
                        if (latestCatalog.isEmptyCatalog && isAgyModelParamRejection(rpcEx)) {
                            val retryFresh = !held.remoteConfigMutated && held.origin == AcpLocalLeaseOrigin.Created
                            failAndRetire(dirty = true, unknownOutcome = false, failure = buildEmptyModelCatalogFailure(
                                operation, held.client, held.binding.externalSessionId, latestCatalog, retryFresh, rpcEx))
                        }
                    }
                    if (mustFail) rejectOption(source, cfgId, targetValue, held.knownConfigValue(cfgId), choicesFor(cfgId),
                        "ACP session rejected config option '$cfgId'.", dirty = true, rpcCause = rpcEx)
                    warnRedacted("Ignoring unsupported ${source.label} '$cfgId' for client '${held.client.id}': ${formatMcpDiagnostic(rpcEx)}")
                }
                AcpLocalConfigOutcome.Disconnected, AcpLocalConfigOutcome.Stale -> {
                    val detail = if (writeResult is AcpLocalConfigOutcome.Disconnected) "ACP environment disconnected during config write."
                    else "ACP attachment is no longer active for config write."
                    failUnknownConfig(step, cfgId, online = false, onlineDetail = detail, offlineDetail = detail)
                }
            }
        }

        for (entry in ordered) {
            if (!entry.required(isAgy)) continue
            val cfgId = entry.id; val targetValue = entry.value; val latestChoices = choicesFor(cfgId)
            val observedValue = if (held.configOptions.isNotEmpty()) held.knownConfigValue(cfgId) else freshEchoedValues[cfgId]
            if (entry.source != AcpConfigOptionSource.AgyFixedMode && entry.unavailable(isAgy, latestChoices)) {
                rejectOption(entry.source, cfgId, targetValue, observedValue, latestChoices,
                    "Target value '$targetValue' for ACP config option '$cfgId' is not in available choices after applying config plan.",
                    held.remoteConfigMutated || wroteOption)
            }
            if (observedValue != targetValue) {
                val detail = if (observedValue == null) "ACP session did not confirm required config option '$cfgId': expected '$targetValue', observed '<none>'."
                else "ACP session config option '$cfgId' does not match target after applying config plan: expected '$targetValue', observed '$observedValue'."
                rejectOption(entry.source, cfgId, targetValue, observedValue, latestChoices, detail, held.remoteConfigMutated || wroteOption)
            }
        }

        if (isAgy && requireActiveModelAtEnd) {
            try {
                requireAgyActiveModelReady(held.client, held.binding.externalSessionId, held.configOptions, modelEntry?.value, modelEntry?.source, operation)
            } catch (failure: Throwable) { failAndRetire(dirty = true, unknownOutcome = false, failure = failure) }
        }
        return wroteOption
    }

    /** Executes stage -> verify final staged [AcpWriteStep] -> consume `K` once -> single-use CAS authorize -> terminal drain. */
    suspend fun executePrompt(
        held: HeldLocalAcpSession,
        parts: List<AcpPromptPart>,
        authority: AcpCallMutationAuthority,
        preemptingControlChanges: Flow<Unit>,
        beforeAuthorizeCheck: suspend () -> Boolean = { true },
        onWireSendEntered: () -> Unit = {},
        onUpdate: suspend (AcpV1SessionUpdate) -> Unit,
        onConfigObserved: suspend (List<AcpConfigOption>) -> Unit = {},
        onCompactSupport: (Boolean) -> Unit = {},
        onQuarantineRequired: suspend () -> Unit = {},
        canSendStopCancel: suspend () -> Boolean,
        canPreempt: suspend () -> Boolean,
        writeTimeoutMs: Long = MaxAcpLocalOperationTimeoutMillis,
    ): AcpPromptOutcome {
        require(held.pin.compactCommandId == null) { "Cannot execute a normal ACP prompt on a compact-pinned call." }
        require(parts.isNotEmpty()) { "ACP prompt parts must not be empty." }
        held.requireStepOpen()

        val partsArray = encodePromptPartsJson(parts)
        val encodedParts = AcpContractJson.encodeToString(JsonArray.serializer(), partsArray).encodeToByteArray()
        require(encodedParts.size in 1..MaxAcpLocalStagePayloadBytes) {
            "ACP prompt stage payload (${encodedParts.size} bytes) exceeds $MaxAcpLocalStagePayloadBytes-byte limit."
        }
        val rawParams = acpPromptWriteParams(held.binding.externalSessionId, partsArray)
        val rawLineBytes = encodedPromptLineBytes(rawParams)
        require(rawLineBytes in 1..AcpStreamMaxLineBytes) {
            "ACP session/prompt line ($rawLineBytes bytes) exceeds $AcpStreamMaxLineBytes-byte limit."
        }
        val rawDigest = acpWriteContentSha256(AcpMethodPrompt, rawParams)

        val stageId = UUID.randomUUID().toString()
        val step: AcpWriteStep = when (val staged = client.stagePrompt(held.binding, stageId, encodedParts)) {
            is AcpLocalStageOutcome.Staged -> try {
                held.validateStagedPromptStep(stageId, staged, rawLineBytes, rawDigest)
            } catch (invalid: IllegalArgumentException) {
                abortStageSafely(held.binding, stageId)
                held.sealSteps()
                throw IllegalStateException("ACP prompt stage verification failed: ${invalid.message}", invalid)
            }
            is AcpLocalStageOutcome.Rejected ->
                throw IllegalStateException("ACP prompt stage rejected (${staged.stage}): ${staged.message}")
            is AcpLocalStageOutcome.Stale -> { held.sealSteps(); return AcpPromptOutcome.NotSent }
        }

        val ready = try {
            ensureAuthorizedForMutation(held, step, authority) { beforeAuthorizeCheck() && !canPreempt() }
        } catch (failure: Throwable) {
            abortStageSafely(held.binding, stageId)
            throw failure
        }
        if (!ready) { abortStageSafely(held.binding, stageId); return AcpPromptOutcome.NotSent }

        return when (
            val result = authorizeAndDrainTerminalStep(
                held, "prompt", stageId, step, writeTimeoutMs, preemptingControlChanges, onWireSendEntered,
                onUpdate, onConfigObserved, onCompactSupport, onQuarantineRequired, canSendStopCancel, canPreempt, abortStageOnDeclined = true,
            )
        ) {
            is TerminalStepResult.NotSent -> AcpPromptOutcome.NotSent
            is TerminalStepResult.Completed -> AcpPromptOutcome.Completed(
                result.result, result.preemptionWon, result.cancelWritesEntered, result.dirtyCancelExit, result.quarantined, false,
            )
            is TerminalStepResult.PeerRejected -> throw result.rpc
            is TerminalStepResult.TimedOut -> AcpPromptOutcome.TimedOut(held.binding.externalSessionId, result.quarantined, false)
            is TerminalStepResult.Unknown -> throw AcpCallOutcomeUnknownException(held.call, step, result.reason, result.cause)
        }
    }

    /** Executes one native ACP `/compact` attempt on [held] with shared [acpCompactWriteStepSha256] and monotonic [AcpWriteStep]. */
    suspend fun executeNativeCompact(
        held: HeldLocalAcpSession,
        authority: AcpCallMutationAuthority,
        beforeAuthorize: suspend () -> Boolean = { true },
        onConfigObserved: suspend (List<AcpConfigOption>) -> Unit = {},
        canSendStopCancel: suspend () -> Boolean = { false },
        writeTimeoutMs: Long = MaxAcpLocalOperationTimeoutMillis,
    ): AcpNativeCompactOutcome {
        if (held.dirty || held.retired || held.remoteOutcomeUnknown || held.hasInFlightStep) {
            return AcpNativeCompactOutcome.NotSent("attachment_dirty", "ACP attachment is dirty, retired, or busy and cannot run native /compact.")
        }
        if (held.pin.compactCommandId == null) {
            return AcpNativeCompactOutcome.NotSent("purpose_mismatch", "ACP native /compact requires a compactCommandId on the call pin.")
        }
        if (!held.nativeCompact) {
            return AcpNativeCompactOutcome.NotSent("compact_unsupported", "ACP session does not advertise native /compact.")
        }

        val step = held.previewCompactStep()
        if (!ensureAuthorizedForMutation(held, step, authority, beforeAuthorize)) {
            return AcpNativeCompactOutcome.NotSent("before_authorize", "ACP /compact authorization gate declined before dispatch.")
        }

        return when (
            val result = authorizeAndDrainTerminalStep(
                held, "/compact", "compact-${UUID.randomUUID()}", step, writeTimeoutMs,
                preemptingControlChanges = null, onWireSendEntered = {}, onUpdate = null,
                onConfigObserved = onConfigObserved, onCompactSupport = {}, onQuarantineRequired = {},
                canSendStopCancel = canSendStopCancel, canPreempt = null, abortStageOnDeclined = false,
            )
        ) {
            is TerminalStepResult.NotSent -> AcpNativeCompactOutcome.NotSent(result.stage, result.reason)
            is TerminalStepResult.Completed -> {
                remoteContextRegistry.invalidate(held.attachmentKey)
                val cleanEndTurn = result.result.stopReason == "end_turn" && result.cancelWritesEntered == 0 && !result.dirtyCancelExit
                if (!cleanEndTurn) {
                    retireAttachment(held, unknownOutcome = false)
                    AcpNativeCompactOutcome.Rejected(
                        "ACP /compact did not finish cleanly with end_turn (stopReason=${result.result.stopReason.withoutNul()}, " +
                            "cancelWritesEntered=${result.cancelWritesEntered}, dirty=${result.dirtyCancelExit}).",
                        stopReason = result.result.stopReason,
                        cancelWritesEntered = result.cancelWritesEntered,
                        dirtyCancelExit = result.dirtyCancelExit,
                    )
                } else {
                    try {
                        currentCoroutineContext().ensureActive()
                        authority.verifyAuthority(held.binding, step)
                    } catch (failure: Throwable) {
                        retireAttachment(held, unknownOutcome = false, primaryFailure = failure)
                        throw failure
                    }
                    AcpNativeCompactOutcome.CompletedEndTurn(held.binding, result.result)
                }
            }
            is TerminalStepResult.PeerRejected -> AcpNativeCompactOutcome.Rejected(
                "ACP /compact rejected by peer (${result.stage}): ${result.message}",
                result.rpc, cancelWritesEntered = result.cancelWritesEntered, dirtyCancelExit = result.dirtyCancelExit,
            )
            is TerminalStepResult.TimedOut -> AcpNativeCompactOutcome.Unconfirmed("ACP /compact timed out waiting for terminal event.")
            is TerminalStepResult.Unknown -> AcpNativeCompactOutcome.Unconfirmed(result.reason, result.cause)
        }
    }

    suspend fun release(held: HeldLocalAcpSession, retireAfterUse: Boolean = false) {
        held.sealSteps()
        val effectiveRetire = retireAfterUse || held.dirty || held.remoteOutcomeUnknown
        if (effectiveRetire) {
            held.markDirty()
            remoteContextRegistry.invalidate(held.binding)
        }
        if (held.retired) return
        client.release(held.binding.call, held.binding.attachmentGeneration, effectiveRetire)
        if (effectiveRetire) held.markRetired()
    }

    suspend fun release(binding: AcpCallBinding, retireAfterUse: Boolean = false) {
        if (retireAfterUse) remoteContextRegistry.invalidate(binding)
        client.release(binding.call, binding.attachmentGeneration, retireAfterUse)
    }

    suspend fun clearSettledCall(call: AcpCallIdentity): Boolean = client.clearSettledCall(call)

    /** Clears the Redis call-ledger occupancy pin ONLY when no step on [held] is in flight or unconfirmed. */
    suspend fun clearSettledCallIfConfirmed(held: HeldLocalAcpSession): Boolean =
        if (held.canClearSettledCall) client.clearSettledCall(held.binding.call) else false

    private suspend fun authorizeAndDrainTerminalStep(
        held: HeldLocalAcpSession,
        opLabel: String,
        stageId: String,
        step: AcpWriteStep,
        writeTimeoutMs: Long,
        preemptingControlChanges: Flow<Unit>?,
        onWireSendEntered: () -> Unit,
        onUpdate: (suspend (AcpV1SessionUpdate) -> Unit)?,
        onConfigObserved: suspend (List<AcpConfigOption>) -> Unit,
        onCompactSupport: (Boolean) -> Unit,
        onQuarantineRequired: suspend () -> Unit,
        canSendStopCancel: suspend () -> Boolean,
        canPreempt: (suspend () -> Boolean)?,
        abortStageOnDeclined: Boolean,
    ): TerminalStepResult {
        val binding = held.binding
        val boundedTimeoutMs = writeTimeoutMs.coerceIn(1L, MaxAcpLocalOperationTimeoutMillis)
        held.beginTerminalStep(step)

        var authorizeLostReply = false
        var authorizeFailure: Exception? = null
        try {
            if (!client.authorizePrompt(binding, stageId, step, boundedTimeoutMs)) {
                held.finishTerminalStep(step, unknownOutcome = false)
                if (abortStageOnDeclined) abortStageSafely(binding, stageId)
                return TerminalStepResult.NotSent("authorize", "Could not authorize ACP $opLabel.")
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                tryStopCancelOnce(binding, canSendStopCancel)
                held.finishTerminalStep(step, unknownOutcome = true)
                retireAttachment(held, unknownOutcome = true, primaryFailure = cancelled)
            }
            throw cancelled
        } catch (failure: Exception) {
            if (failure.isProviderWriteOwnershipLost()) {
                held.finishTerminalStep(step, unknownOutcome = true)
                retireAttachment(held, unknownOutcome = true, primaryFailure = failure)
                throw failure
            }
            // Lost authorize reply: never re-authorize or presume hot reuse; inspect only this call's stream.
            authorizeLostReply = true
            authorizeFailure = failure
            held.markDirty()
        }

        fun finishNotSent(stage: String, reason: String): TerminalStepResult {
            held.finishTerminalStep(step, unknownOutcome = false)
            if (authorizeLostReply) held.markDirty()
            return TerminalStepResult.NotSent(stage, reason)
        }

        suspend fun finishUnknown(reason: String, cause: Throwable? = authorizeFailure): TerminalStepResult {
            held.finishTerminalStep(step, unknownOutcome = true)
            retireAttachment(held, unknownOutcome = true, primaryFailure = cause)
            return TerminalStepResult.Unknown(reason, cause)
        }

        val promptStart = timeSource.markNow()
        var wireEnteredNotified = false
        var preemptionWon = false
        var quarantinedBeforeResend = false
        var cancelWritesEntered = 0
        var terminal: AcpLocalCallEvent? = null
        val assembler = AcpLocalCallEventAssembler(binding) { acked -> client.ackEvents(binding, acked) }
        var timedOut = false
        var probeTimedOut = false
        var anyChunkObserved = false

        try {
            coroutineScope {
                var budgetTimerJob: Job? = null
                var probeTimerJob: Job? = null
                val readerJob = launch {
                    client.observeEventChunks(binding).collect { chunk ->
                        if (!anyChunkObserved) { anyChunkObserved = true; probeTimerJob?.cancel() }
                        val event = assembler.accept(chunk) ?: return@collect
                        if (!wireEnteredNotified && event !is AcpLocalCallEvent.NotAttempted) {
                            wireEnteredNotified = true; onWireSendEntered()
                        }
                        when (event) {
                            is AcpLocalCallEvent.SessionUpdate -> onUpdate?.invoke(event.update)
                            is AcpLocalCallEvent.SessionUpdateBatch -> onUpdate?.let { emit -> event.updates.forEach { emit(it) } }
                            is AcpLocalCallEvent.ConfigObserved -> if (event.externalSessionId == binding.externalSessionId) {
                                held.configOptions = event.options
                                held.configRev = maxOf(held.configRev, event.configRev)
                                onConfigObserved(event.options)
                            }
                            is AcpLocalCallEvent.CompactSupport -> if (event.externalSessionId == binding.externalSessionId) {
                                held.nativeCompact = event.supported; onCompactSupport(event.supported)
                            }
                            is AcpLocalCallEvent.Completed, is AcpLocalCallEvent.NotAttempted,
                            is AcpLocalCallEvent.Failed, is AcpLocalCallEvent.Interrupted, -> terminal = event
                        }
                    }
                    if (terminal == null) terminal = assembler.finishStream()
                }
                if (authorizeLostReply) {
                    probeTimerJob = launch {
                        delay(LostAuthorizeProbeTimeoutMs)
                        if (!anyChunkObserved && terminal == null) {
                            probeTimedOut = true
                            readerJob.cancel(CancellationException("ACP $opLabel lost-authorize original-call probe expired"))
                        }
                    }
                }
                val cancelJob = if (preemptingControlChanges != null && canPreempt != null) {
                    launch {
                        var wonAt: ComparableTimeMark? = null
                        var nextSlot = 0
                        preemptingControlChanges.collect {
                            if (terminal != null || timedOut || probeTimedOut) return@collect
                            if (!preemptionWon) {
                                if (!canPreempt()) return@collect
                                preemptionWon = true
                                val won = timeSource.markNow()
                                wonAt = won
                                budgetTimerJob = launch {
                                    val rem = (AdapterCancelTotalBudgetMs - won.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L)
                                    if (rem > 0L) delay(rem)
                                    if (terminal == null) {
                                        timedOut = true
                                        readerJob.cancel(CancellationException("ACP cancellation budget expired"))
                                    }
                                }
                            }
                            val t0 = checkNotNull(wonAt)
                            val deltaMs = (t0 - promptStart).inWholeMilliseconds.coerceAtLeast(0L)
                            val schedule = if (deltaMs < 100L) AdapterFastCancelBackoffMs else AdapterSteadyCancelBackoffMs
                            while (nextSlot < schedule.size && terminal == null && !timedOut && !probeTimedOut) {
                                val elapsed = t0.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)
                                if (elapsed >= AdapterCancelTotalBudgetMs) break
                                if (nextSlot > 0) {
                                    val waitMs = (schedule[nextSlot] - elapsed).coerceAtLeast(0L)
                                    if (waitMs > 0L) delay(minOf(waitMs, AdapterCancelTotalBudgetMs - elapsed))
                                }
                                if (terminal != null || timedOut || probeTimedOut || !canPreempt()) return@collect
                                if (nextSlot >= 1 && !quarantinedBeforeResend) {
                                    onQuarantineRequired()
                                    remoteContextRegistry.invalidate(held.attachmentKey)
                                    quarantinedBeforeResend = true
                                }
                                val seq = nextSlot + 1
                                val status = client.cancelPrompt(binding, seq, quarantinedBeforeResend)
                                if (status == AcpLocalCancelStatus.IgnoredNotReady) {
                                    val rem = (AdapterCancelTotalBudgetMs - t0.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L)
                                    if (rem <= 0L) break
                                    delay(minOf(AdapterCancelNotReadyRetryMs, rem))
                                    continue
                                }
                                if (status == AcpLocalCancelStatus.Entered) cancelWritesEntered = maxOf(cancelWritesEntered, seq)
                                if (status == AcpLocalCancelStatus.IgnoredSealed ||
                                    status == AcpLocalCancelStatus.RejectedNeedsFence ||
                                    status == AcpLocalCancelStatus.Stale
                                ) break
                                nextSlot++
                            }
                        }
                    }
                } else null
                try { readerJob.join() } finally {
                    probeTimerJob?.cancel(); budgetTimerJob?.cancel(); cancelJob?.cancel(); assembler.reset()
                }
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                if (terminal == null && cancelWritesEntered == 0) tryStopCancelOnce(binding, canSendStopCancel)
                val provablyNotSent = terminal.isProvablyNotSentTerminal()
                val unknown = !provablyNotSent && !terminal.isConfirmedRemoteTerminal()
                held.finishTerminalStep(step, unknownOutcome = unknown)
                if (provablyNotSent) release(held, retireAfterUse = held.dirty || authorizeLostReply)
                else retireAttachment(held, unknownOutcome = unknown, primaryFailure = cancelled)
            }
            throw cancelled
        } catch (failure: Exception) {
            val provablyNotSent = terminal.isProvablyNotSentTerminal()
            if (failure.isProviderWriteOwnershipLost()) {
                val unknown = !provablyNotSent && !terminal.isConfirmedRemoteTerminal()
                held.finishTerminalStep(step, unknownOutcome = unknown)
                if (!provablyNotSent) retireAttachment(held, unknownOutcome = unknown, primaryFailure = failure)
                throw failure
            }
            if (!provablyNotSent) return finishUnknown("ACP $opLabel event stream failed: ${formatMcpDiagnostic(failure).withoutNul()}", failure)
        }

        if (timedOut && terminal == null) {
            held.finishTerminalStep(step, unknownOutcome = true)
            retireAttachment(held, unknownOutcome = true)
            return TerminalStepResult.TimedOut(quarantinedBeforeResend)
        }
        if (probeTimedOut && terminal == null) {
            val detail = authorizeFailure?.let { formatMcpDiagnostic(it).withoutNul() } ?: "probe_timeout"
            return finishUnknown("ACP $opLabel authorization outcome unknown: $detail")
        }

        return when (val finalEvent = terminal) {
            is AcpLocalCallEvent.NotAttempted ->
                finishNotSent(finalEvent.stage, "ACP $opLabel not attempted (${finalEvent.stage}): ${finalEvent.message}")
            is AcpLocalCallEvent.Completed -> {
                held.finishTerminalStep(step, unknownOutcome = false)
                val totalCancels = maxOf(cancelWritesEntered, finalEvent.cancelWritesEntered)
                val dirty = finalEvent.dirtyCancelExit || quarantinedBeforeResend ||
                    totalCancels >= 2 || (totalCancels >= 1 && finalEvent.result.stopReason != "cancelled")
                if (dirty || authorizeLostReply) held.markDirty()
                TerminalStepResult.Completed(finalEvent.result, preemptionWon, totalCancels, dirty, quarantinedBeforeResend)
            }
            is AcpLocalCallEvent.Failed -> {
                val rpcCode = finalEvent.rpcCode
                val rpcMessage = finalEvent.rpcMessage
                when {
                    !finalEvent.wireSendEntered && rpcCode == null ->
                        finishNotSent(finalEvent.stage, "ACP $opLabel failed before wire send (${finalEvent.stage}): ${finalEvent.message}")
                    rpcCode != null && rpcMessage != null -> {
                        held.finishTerminalStep(step, unknownOutcome = false)
                        val rpc = parseRpcException(rpcCode, rpcMessage, finalEvent.rpcDataJson)
                        retireAttachment(held, unknownOutcome = false, primaryFailure = rpc)
                        TerminalStepResult.PeerRejected(
                            finalEvent.stage, finalEvent.message, rpc, finalEvent.cancelWritesEntered, finalEvent.dirtyCancelExit,
                        )
                    }
                    else -> finishUnknown("ACP $opLabel failed after wire send (${finalEvent.stage}): ${finalEvent.message}")
                }
            }
            is AcpLocalCallEvent.Interrupted -> if (!finalEvent.wireSendEntered) {
                finishNotSent("interrupted", "ACP $opLabel interrupted before wire send: ${finalEvent.message}")
            } else {
                finishUnknown("ACP $opLabel interrupted: ${finalEvent.message}")
            }
            else -> finishUnknown("ACP $opLabel ended without a terminal event.")
        }
    }

    private suspend fun ensureAuthorizedForMutation(
        held: HeldLocalAcpSession,
        step: AcpWriteStep,
        authority: AcpCallMutationAuthority,
        beforeCheck: suspend () -> Boolean,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        authority.verifyAuthority(held.binding, step)
        if (!beforeCheck()) return false
        if (!held.cursorConsumed) {
            authority.consumeCursorBeforeFirstMutation(held.binding, step)
            held.markCursorConsumed()
            currentCoroutineContext().ensureActive()
            authority.verifyAuthority(held.binding, step)
            if (!beforeCheck()) return false
        }
        return true
    }

    private suspend fun tryStopCancelOnce(binding: AcpCallBinding, canSendStopCancel: suspend () -> Boolean) {
        runCatching {
            withTimeoutOrNull(AdapterCancelWriteTimeoutMs) {
                while (canSendStopCancel() && currentCoroutineContext().isActive) {
                    val status = client.cancelPrompt(binding, cancelSeq = 1, cancelUnfencedConfirmed = false, allowCancellingPhase = true)
                    if (status != AcpLocalCancelStatus.IgnoredNotReady) break
                    delay(AdapterCancelNotReadyRetryMs)
                }
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    private suspend fun abortStageSafely(binding: AcpCallBinding, stageId: String) {
        withContext(NonCancellable) {
            runCatching { client.abortStage(binding, stageId) }.onFailure { if (it is CancellationException) throw it }
        }
    }

    private suspend fun retireAttachment(held: HeldLocalAcpSession, unknownOutcome: Boolean, primaryFailure: Throwable? = null) {
        if (unknownOutcome) held.markUnknownRemoteOutcome() else held.markDirty()
        withContext(NonCancellable) {
            remoteContextRegistry.invalidate(held.binding)
            if (!held.retired) {
                try {
                    client.release(held.binding.call, held.binding.attachmentGeneration, retireAfterUse = true)
                    held.markRetired()
                } catch (cleanupFailure: Throwable) {
                    if (cleanupFailure is CancellationException) throw cleanupFailure
                    if (primaryFailure != null) primaryFailure.addSuppressedIfSafe(cleanupFailure)
                    else AdapterLogger.debug(cleanupFailure) { "Could not confirm ACP retirement for '${held.client.id}'." }
                }
            }
        }
    }

    private fun warnRedacted(message: String) { AdapterLogger.warn { redactMcpDiagnostic(message).withoutNul() } }

    private fun parseRpcException(code: String, message: String, dataJson: String?): AcpRpcException =
        AcpRpcException(code, message, dataJson?.let { runCatching { AcpContractJson.parseToJsonElement(it) }.getOrNull() })

    private fun remainingMillis(deadline: ComparableTimeMark): Long = (-deadline.elapsedNow()).inWholeMilliseconds

    private fun AcpLocalCallEvent?.isProvablyNotSentTerminal(): Boolean = when (this) {
        is AcpLocalCallEvent.NotAttempted -> true
        is AcpLocalCallEvent.Failed -> !wireSendEntered && rpcCode == null
        is AcpLocalCallEvent.Interrupted -> !wireSendEntered
        else -> false
    }

    private fun AcpLocalCallEvent?.isConfirmedRemoteTerminal(): Boolean = when (this) {
        is AcpLocalCallEvent.Completed -> true
        is AcpLocalCallEvent.Failed -> rpcCode != null && rpcMessage != null
        else -> false
    }

    /** Checks both [MaxAcpLocalStagePayloadBytes] and [AcpStreamMaxLineBytes] including [reservedPrefixParts]. */
    fun fitsPromptBudget(
        externalSessionId: String,
        reservedPrefixParts: List<AcpPromptPart>,
        candidateParts: List<AcpPromptPart>,
        maxStageBytes: Int = MaxAcpLocalStagePayloadBytes,
        maxLineBytes: Int = AcpStreamMaxLineBytes,
    ): Boolean {
        if (candidateParts.isEmpty()) return false
        val remaining = remainingPromptPartBytes(
            externalSessionId, reservedPrefixParts, candidateParts.subList(0, candidateParts.size - 1), maxStageBytes, maxLineBytes,
        )
        return remaining >= 0L && encodedPromptPartBytes(candidateParts.last()).toLong() <= remaining
    }

    /** Remaining encoded UTF-8 JSON bytes for one additional prompt part, or `-1` if fixed content exceeds budget. */
    fun remainingPromptPartBytes(
        externalSessionId: String,
        reservedPrefixParts: List<AcpPromptPart>,
        fixedParts: List<AcpPromptPart>,
        maxStageBytes: Int = MaxAcpLocalStagePayloadBytes,
        maxLineBytes: Int = AcpStreamMaxLineBytes,
    ): Long {
        val stageBudget = maxStageBytes.toLong()
        val lineBudget = maxLineBytes.toLong()
        var stageBytes = 2L + fixedParts.size.toLong()
        if (stageBytes > stageBudget) return -1L
        var lineBytes = basePromptRequestBytes(externalSessionId) + (reservedPrefixParts.size + fixedParts.size).toLong()
        if (lineBytes > lineBudget) return -1L
        for (part in reservedPrefixParts) {
            lineBytes += encodedPromptPartBytes(part).toLong()
            if (lineBytes > lineBudget) return -1L
        }
        for (part in fixedParts) {
            val partBytes = encodedPromptPartBytes(part).toLong()
            stageBytes += partBytes
            if (stageBytes > stageBudget) return -1L
            lineBytes += partBytes
            if (lineBytes > lineBudget) return -1L
        }
        return minOf(stageBudget - stageBytes, lineBudget - lineBytes)
    }

    private fun basePromptRequestBytes(externalSessionId: String): Long =
        encodedPromptLineBytes(acpPromptWriteParams(externalSessionId, JsonArray(emptyList()))).toLong()

    private fun encodedPromptLineBytes(params: JsonObject): Int {
        val request = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", WorstCasePromptRpcId)
            put("method", AcpMethodPrompt)
            put("params", params)
        }
        return AcpContractJson.encodeToString(JsonObject.serializer(), request).encodeToByteArray().size
    }

    private fun encodePromptPartJson(part: AcpPromptPart): JsonObject = buildJsonObject {
        when (part) {
            is AcpPromptPart.Text -> { put("type", "text"); put("text", part.text) }
            is AcpPromptPart.Image -> { put("type", "image"); put("data", part.dataBase64); put("mimeType", part.mimeType) }
        }
    }

    internal fun encodedPromptPartBytes(part: AcpPromptPart): Int =
        AcpContractJson.encodeToString(JsonObject.serializer(), encodePromptPartJson(part)).encodeToByteArray().size

    private fun encodePromptPartsJson(parts: List<AcpPromptPart>): JsonArray = buildJsonArray {
        for (part in parts) add(encodePromptPartJson(part))
    }
}
