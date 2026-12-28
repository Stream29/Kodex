package io.github.stream29.kodex.provider.llm.acp

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpLaunchKey
import io.github.stream29.kodex.acp.backend.AcpLocalCallClient
import io.github.stream29.kodex.acp.backend.AcpLocalCallEventAssembler
import io.github.stream29.kodex.acp.backend.projectionHash
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpPromptCommit
import io.github.stream29.kodex.acp.contract.AcpPromptCommitIntent
import io.github.stream29.kodex.acp.contract.AcpRpcException
import io.github.stream29.kodex.acp.contract.AcpV1PromptResult
import io.github.stream29.kodex.acp.contract.AcpV1SessionUpdate
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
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
import io.github.stream29.kodex.env.protocol.MaxAcpLocalOperationTimeoutMillis
import io.github.stream29.kodex.env.protocol.MaxAcpLocalStagePayloadBytes
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import java.util.UUID
import kotlin.time.ComparableTimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val AdapterLogger = KotlinLogging.logger {}
private const val AdapterCancelTotalBudgetMs = 8_000L
private const val AdapterCancelWriteTimeoutMs = 3_000L
private const val AdapterCancelNotReadyRetryMs = 25L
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
        agentId == binding.call.agentId &&
            environmentId == binding.call.environmentId.value &&
            connectionGeneration == binding.call.generation.value &&
            invocationId == binding.call.invocationId &&
            bridgeId == binding.call.bridgeId &&
            clientId == binding.call.clientId &&
            cwd == binding.call.cwd &&
            externalSessionId == binding.externalSessionId &&
            attachmentGeneration == binding.attachmentGeneration
}

/**
 * In-memory, bounded per-attachment fingerprints of confirmed complete remote-context deliveries.
 * Never persisted: release, quarantine, compact, restart, or replica switch forces a fresh sync.
 */
internal class AcpRemoteContextRegistry(
    private val maxEntries: Int = DefaultMaxTrackedAttachments,
) {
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

    fun invalidate(key: AcpAttachmentKey) {
        synchronized(lock) { delivered.remove(key) }
    }

    fun invalidate(binding: AcpCallBinding) {
        synchronized(lock) { delivered.keys.removeIf { it.matches(binding) } }
    }

    fun invalidateAgent(agentId: AgentId) {
        synchronized(lock) { delivered.keys.removeIf { it.agentId == agentId } }
    }
}

internal val DefaultAcpRemoteContextRegistry: AcpRemoteContextRegistry = AcpRemoteContextRegistry()

internal class LiveConfigWrites {
    val changed: MutableList<String> = mutableListOf()
    var pending: String? = null
}

/** Held stateless call lease returned by one Daemon acquire. */
internal class HeldLocalAcpSession(
    val binding: AcpCallBinding,
    val client: AcpClientConfig,
    val origin: AcpLocalLeaseOrigin,
    configOptions: List<AcpConfigOption>,
    configRev: Long,
    nativeCompact: Boolean,
) {
    @Volatile var configOptions: List<AcpConfigOption> = configOptions
    @Volatile var configRev: Long = configRev
    @Volatile var nativeCompact: Boolean = nativeCompact
    val launchHash: String =
        AcpLaunchKey(client.environmentId, client.command, client.args).projectionHash()

    val attachmentKey: AcpAttachmentKey = AcpAttachmentKey(
        agentId = binding.call.agentId,
        environmentId = binding.call.environmentId.value,
        connectionGeneration = binding.call.generation.value,
        invocationId = binding.call.invocationId,
        bridgeId = binding.call.bridgeId,
        clientId = binding.call.clientId,
        cwd = binding.call.cwd,
        launchHash = launchHash,
        externalSessionId = binding.externalSessionId,
        attachmentGeneration = binding.attachmentGeneration,
    )

    fun knownConfigValue(id: String): String? =
        configOptions.lastOrNull { it.id == id }?.currentValue?.takeIf(String::isNotBlank)

    fun toAttachResult(acquired: AcpLocalAcquireOutcome.Acquired): AcpAttachResult = when (acquired.origin) {
        AcpLocalLeaseOrigin.Reused -> AcpAttachResult.Reused(
            acquired.binding.externalSessionId,
            configOptions,
            acquired.systemPromptDelivery,
        )
        AcpLocalLeaseOrigin.Restored -> AcpAttachResult.Resumed(
            acquired.binding.externalSessionId,
            configOptions,
            acquired.systemPromptDelivery,
        )
        AcpLocalLeaseOrigin.Created -> AcpAttachResult.Created(
            acquired.binding.externalSessionId,
            configOptions,
            acquired.systemPromptDelivery,
        )
    }
}

/**
 * Thin Worker-side adapter bridging stateless [AcpLocalCallClient] operations to
 * [AcpLlmProvider]'s contracts without retaining process ownership or raw byte streams.
 */
internal class DaemonAcpCallAdapter(
    private val client: AcpLocalCallClient,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val remoteContextRegistry: AcpRemoteContextRegistry = DefaultAcpRemoteContextRegistry,
) {
    suspend fun acquire(target: AcpLocalTarget, mode: AcpLocalAcquireMode): AcpLocalAcquireOutcome =
        client.acquire(target, mode)

    suspend fun writeConfig(
        binding: AcpCallBinding,
        configId: String,
        value: String,
        timeoutMs: Long = MaxAcpLocalOperationTimeoutMillis,
    ): AcpLocalConfigOutcome {
        val opId = UUID.randomUUID().toString()
        return client.writeConfig(binding, opId, configId, value, timeoutMs)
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

    /** Applies the ordered config plan over the held Daemon lease, skipping matching cached values. */
    suspend fun applyConfigPlan(
        held: HeldLocalAcpSession,
        operation: String,
        configOverrides: Map<String, String>,
        frozenDefaultModel: String?,
        includeDefaults: Boolean,
        includeAgyFixedMode: Boolean,
        isAgy: Boolean,
        requireActiveModelAtEnd: Boolean,
        writes: LiveConfigWrites? = null,
        liveReconfigure: Boolean = false,
        beforeWrite: suspend () -> Unit = {},
        afterWriteCheck: () -> Unit = {},
        isEnvStillOnline: () -> Boolean = { true },
    ): Boolean {
        val entries = AcpProviderSupport.buildConfigPlan(
            clientConfig = held.client,
            configOverrides = configOverrides,
            frozenDefaultModel = frozenDefaultModel,
            includeDefaults = includeDefaults,
            includeAgyFixedMode = includeAgyFixedMode,
            isAgy = isAgy,
        )
        val modelEntry = entries.firstOrNull { it.id == "model" }
        val ordered = if (isAgy) {
            entries.sortedBy { entry ->
                when (entry.id) {
                    "model" -> 0
                    "thought_level" -> 1
                    "mode" -> 3
                    else -> 2
                }
            }
        } else entries

        var wroteOption = false
        var verifiedModelForDependents = false
        for (entry in ordered) {
            val cfgId = entry.id
            val targetValue = entry.value
            val source = entry.source
            val mustFail = entry.required(isAgy)
            val optionMeta = held.configOptions.lastOrNull { it.id == cfgId }
            val availableChoices = optionMeta?.validChoiceValues().orEmpty()
            val observedValue = held.knownConfigValue(cfgId)

            if (source != AcpConfigOptionSource.AgyFixedMode) {
                if (targetValue.isBlank()) {
                    if (mustFail) {
                        throw buildConfigOptionRejection(
                            operation, held.client, source, cfgId, targetValue, observedValue, availableChoices,
                            "Target value for ACP config option '$cfgId' must not be blank.",
                        )
                    }
                    continue
                }
                if (entry.unavailable(isAgy, availableChoices)) {
                    if (mustFail) {
                        throw buildConfigOptionRejection(
                            operation, held.client, source, cfgId, targetValue, observedValue, availableChoices,
                            "Target value '$targetValue' for ACP config option '$cfgId' is not in available choices.",
                        )
                    }
                    AdapterLogger.warn {
                        redactMcpDiagnostic(
                            "Ignoring unavailable ${source.label} '$cfgId'='$targetValue' for client '${held.client.id}'.",
                        ).withoutNul()
                    }
                    continue
                }
            }
            if (observedValue == targetValue) continue
            if (isAgy && cfgId != "model" && cfgId != "mode" && !verifiedModelForDependents) {
                requireAgyActiveModelReady(
                    held.client, held.binding.externalSessionId, held.configOptions,
                    modelEntry?.value, modelEntry?.source, operation,
                )
                verifiedModelForDependents = true
            }
            beforeWrite()
            currentCoroutineContext().ensureActive()
            afterWriteCheck()

            writes?.pending = cfgId
            val writeResult: AcpLocalConfigOutcome = if (liveReconfigure) {
                var timedOutOnline = false
                val result = withContext(NonCancellable) {
                    withLiveConfigBudget(
                        write = { writeConfig(held.binding, cfgId, targetValue, LiveConfigWriteTimeoutMs) },
                        retire = { timedOutOnline = isEnvStillOnline() },
                    )
                }
                if (result == null) {
                    withContext(NonCancellable) { release(held.binding, retireAfterUse = true) }
                    currentCoroutineContext().ensureActive()
                    if (timedOutOnline && isEnvStillOnline()) {
                        throw buildAttachFailure(
                            operation, "config_option:$cfgId", held.client,
                            "timed out waiting for live config option '$cfgId' write after $LiveConfigWriteTimeoutMs ms",
                            retryable = false,
                        )
                    }
                    throw RecoverableTurnInterruptionException(
                        "ACP disconnected during live config option '$cfgId' write.",
                    )
                }
                result
            } else {
                writeConfig(held.binding, cfgId, targetValue, LiveConfigWriteTimeoutMs)
            }

            when (writeResult) {
                is AcpLocalConfigOutcome.Succeeded -> {
                    writes?.changed?.add(cfgId)
                    writes?.pending = null
                    held.configOptions = writeResult.options
                    held.configRev = maxOf(held.configRev, writeResult.configRev)
                    publishConfig(held)
                    afterWriteCheck()
                    wroteOption = true
                    val freshObserved = writeResult.freshObservedValue
                    if (freshObserved != null && freshObserved != targetValue) {
                        val latestChoices = held.configOptions.lastOrNull { it.id == cfgId }?.validChoiceValues().orEmpty()
                        if (mustFail) {
                            throw buildConfigOptionRejection(
                                operation, held.client, source, cfgId, targetValue, freshObserved, latestChoices,
                                "ACP session did not apply config option '$cfgId': expected '$targetValue', observed '$freshObserved'.",
                            )
                        }
                    }
                }
                is AcpLocalConfigOutcome.Rejected -> {
                    writes?.pending = null
                    val rpcEx = AcpRpcException(writeResult.rpcCode.orEmpty(), writeResult.message)
                    if (isAgy && cfgId == "model") {
                        val latestCatalog = listModels(held.configOptions)
                        if (latestCatalog.isEmptyCatalog && isAgyModelParamRejection(rpcEx)) {
                            throw buildEmptyModelCatalogFailure(
                                operation, held.client, held.binding.externalSessionId, latestCatalog,
                                retryable = true, rpcCause = rpcEx,
                            )
                        }
                    }
                    if (mustFail) {
                        val latestChoices = held.configOptions.lastOrNull { it.id == cfgId }?.validChoiceValues().orEmpty()
                        throw buildConfigOptionRejection(
                            operation, held.client, source, cfgId, targetValue,
                            held.knownConfigValue(cfgId), latestChoices,
                            "ACP session rejected config option '$cfgId'.",
                            rpcCause = rpcEx,
                        )
                    }
                    AdapterLogger.warn {
                        redactMcpDiagnostic(
                            "Ignoring unsupported ${source.label} '$cfgId' for client '${held.client.id}': ${formatMcpDiagnostic(rpcEx)}",
                        ).withoutNul()
                    }
                }
                AcpLocalConfigOutcome.Disconnected -> {
                    writes?.pending = null
                    throw RecoverableTurnInterruptionException("ACP environment disconnected during config write.")
                }
                AcpLocalConfigOutcome.Stale -> {
                    writes?.pending = null
                    throw RecoverableTurnInterruptionException("ACP attachment is no longer active for config write.")
                }
            }
        }

        if (isAgy && requireActiveModelAtEnd) {
            requireAgyActiveModelReady(
                held.client, held.binding.externalSessionId, held.configOptions,
                modelEntry?.value, modelEntry?.source, operation,
            )
        }
        return wroteOption
    }

    /**
     * Holds the acquired attachment across the owner's PG decision:
     * - `Committed`: never rolls back the live options.
     * - `NotCommitted` with no uncertain pending write: restores and verifies previous values.
     * - Otherwise: retires the exact attachment.
     */
    suspend fun <T> withLiveConfigOptions(
        held: HeldLocalAcpSession,
        previous: AgentRunnerSettings.Acp,
        target: AgentRunnerSettings.Acp,
        isAgy: Boolean,
        isEnvStillOnline: () -> Boolean,
        beforeWrite: suspend () -> Unit,
        commit: suspend (report: (AcpConfigCommit) -> Unit) -> T,
    ): T {
        val writes = LiveConfigWrites()
        var decision = AcpConfigCommit.NotCommitted
        var retireAfterUse = false
        val oldOptions = previous.recoverableOptions()
        val targetOptions = target.recoverableOptions()
        try {
            if (oldOptions.keys != targetOptions.keys) {
                retireAfterUse = true
                throw IllegalArgumentException(
                    "Cannot prewrite ACP config options when recoverable option key sets differ.",
                )
            }
            applyConfigPlan(
                held = held,
                operation = "reconfigure",
                configOverrides = target.providerConfig.value.overrides,
                frozenDefaultModel = target.frozenDefaultModel,
                includeDefaults = false,
                includeAgyFixedMode = false,
                isAgy = isAgy,
                requireActiveModelAtEnd = false,
                writes = writes,
                liveReconfigure = true,
                beforeWrite = beforeWrite,
                isEnvStillOnline = isEnvStillOnline,
            )
            currentCoroutineContext().ensureActive()
            decision = AcpConfigCommit.Unknown
            return commit { decision = it }
        } catch (failure: Throwable) {
            if (decision == AcpConfigCommit.NotCommitted &&
                (failure !is Exception || failure.isProviderWriteOwnershipLost())
            ) decision = AcpConfigCommit.Unknown
            throw failure
        } finally {
            if (decision != AcpConfigCommit.Committed && (writes.pending != null || writes.changed.isNotEmpty())) {
                var restored = false
                try {
                    if (decision == AcpConfigCommit.NotCommitted && writes.pending == null &&
                        currentCoroutineContext().isActive && isEnvStillOnline()
                    ) {
                        if (oldOptions.keys.containsAll(writes.changed)) {
                            beforeWrite()
                            applyConfigPlan(
                                held = held,
                                operation = "reconfigure_restore",
                                configOverrides = oldOptions.filterKeys { it in writes.changed },
                                frozenDefaultModel = null,
                                includeDefaults = false,
                                includeAgyFixedMode = false,
                                isAgy = isAgy,
                                requireActiveModelAtEnd = false,
                                liveReconfigure = true,
                                beforeWrite = beforeWrite,
                                isEnvStillOnline = isEnvStillOnline,
                            )
                            restored = currentCoroutineContext().isActive && isEnvStillOnline() &&
                                writes.changed.all { id -> held.knownConfigValue(id) == oldOptions.getValue(id) }
                        }
                    }
                } catch (failure: Exception) {
                    if (failure.isProviderWriteOwnershipLost()) {
                        withContext(NonCancellable) {
                            release(held.binding, retireAfterUse = true)
                            clearSettledCall(held.binding.call)
                        }
                        throw failure
                    }
                    AdapterLogger.debug(failure) { "Could not verify restoration of ACP options; retiring attachment." }
                } finally {
                    if (!restored) retireAfterUse = true
                }
            }
            withContext(NonCancellable) {
                release(held.binding, retireAfterUse = retireAfterUse)
                clearSettledCall(held.binding.call)
            }
        }
    }

    /**
     * Executes the two-phase stage -> commit C -> small authorize -> ordered event drain protocol
     * while preserving cooperative cancellation (`8s` fast/slow backoff + `cancel_unfenced` confirm
     * before `cancel_2`) and single explicit Stop cancel when `cancelWrites == 0`.
     */
    suspend fun executePrompt(
        binding: AcpCallBinding,
        parts: List<AcpPromptPart>,
        commitIntent: AcpPromptCommitIntent,
        commitCursor: suspend () -> AcpPromptCommit,
        preemptingControlChanges: Flow<Unit>,
        beforeCommitCheck: suspend () -> Boolean,
        onWireSendEntered: () -> Unit = {},
        onUpdate: suspend (AcpV1SessionUpdate) -> Unit,
        onConfigObserved: suspend (List<AcpConfigOption>) -> Unit = {},
        onCompactSupport: (Boolean) -> Unit = {},
        onQuarantineRequired: suspend () -> Unit,
        canSendStopCancel: suspend () -> Boolean,
        canPreempt: suspend () -> Boolean,
        writeTimeoutMs: Long = MaxAcpLocalOperationTimeoutMillis,
        isCompact: Boolean = false,
    ): AcpPromptOutcome {
        val stageId = UUID.randomUUID().toString()
        if (!isCompact) {
            val encodedParts = encodePromptParts(parts)
            when (val staged = client.stagePrompt(binding, stageId, encodedParts)) {
                is AcpLocalStageOutcome.Staged -> Unit
                is AcpLocalStageOutcome.Rejected ->
                    throw IllegalStateException("ACP prompt stage rejected (${staged.stage}): ${staged.message}")
                is AcpLocalStageOutcome.Stale -> return AcpPromptOutcome.NotSent
            }
        }
        var committed = false
        try {
            if (!beforeCommitCheck()) {
                if (!isCompact) client.abortStage(binding, stageId)
                return AcpPromptOutcome.NotSent
            }
            if (!client.recordCommitIntent(binding, commitIntent)) {
                if (!isCompact) client.abortStage(binding, stageId)
                return AcpPromptOutcome.NotSent
            }
            val actualCommit = try {
                commitCursor()
            } catch (_: PromptPreSendYield) {
                if (!isCompact) client.abortStage(binding, stageId)
                return AcpPromptOutcome.NotSent
            }
            committed = true
            if (!client.recordCommitted(binding, actualCommit)) {
                if (!isCompact) client.abortStage(binding, stageId)
                return AcpPromptOutcome.NotSent
            }
            val authorized = client.authorizePrompt(binding, stageId, actualCommit, writeTimeoutMs, isCompact)
            if (!authorized) {
                if (!isCompact) client.abortStage(binding, stageId)
                return AcpPromptOutcome.NotSent
            }
        } catch (cancelled: CancellationException) {
            if (!committed && !isCompact) {
                withContext(NonCancellable) { client.abortStage(binding, stageId) }
            }
            throw cancelled
        }

        val promptStart = timeSource.markNow()
        var wireEnteredNotified = false
        var preemptionWon = false
        var quarantinedBeforeResend = false
        var cancelWritesEntered = 0
        var terminal: AcpLocalCallEvent? = null
        val assembler = AcpLocalCallEventAssembler(binding) { ackedChunks ->
            client.ackEvents(binding, ackedChunks)
        }
        val budgetExpired = CompletableDeferred<Unit>()
        var timedOut = false
        try {
            coroutineScope {
                var budgetTimerJob: Job? = null
                val readerJob = launch {
                    client.observeEventChunks(binding).collect { chunk ->
                        val event = assembler.accept(chunk) ?: return@collect
                        if (!wireEnteredNotified && event !is AcpLocalCallEvent.NotAttempted) {
                            wireEnteredNotified = true
                            onWireSendEntered()
                        }
                        when (event) {
                            is AcpLocalCallEvent.SessionUpdate -> onUpdate(event.update)
                            is AcpLocalCallEvent.SessionUpdateBatch -> event.updates.forEach { onUpdate(it) }
                            is AcpLocalCallEvent.ConfigObserved -> onConfigObserved(event.options)
                            is AcpLocalCallEvent.CompactSupport -> onCompactSupport(event.supported)
                            is AcpLocalCallEvent.Completed,
                            is AcpLocalCallEvent.NotAttempted,
                            is AcpLocalCallEvent.Failed,
                            is AcpLocalCallEvent.Interrupted,
                            -> terminal = event
                        }
                    }
                    if (terminal == null) {
                        terminal = assembler.finishStream()
                    }
                }
                val cancelJob = launch {
                    var wonAt: ComparableTimeMark? = null
                    preemptingControlChanges.collect {
                        if (terminal != null || timedOut) return@collect
                        if (!preemptionWon) {
                            if (!canPreempt()) return@collect
                            preemptionWon = true
                            val won = timeSource.markNow()
                            wonAt = won
                            budgetTimerJob = launch {
                                val remaining = (AdapterCancelTotalBudgetMs - won.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L)
                                if (remaining > 0L) delay(remaining)
                                if (terminal == null) {
                                    timedOut = true
                                    budgetExpired.complete(Unit)
                                    readerJob.cancel(CancellationException("ACP cancellation budget expired"))
                                }
                            }
                        }
                        val t0 = checkNotNull(wonAt)
                        val deltaMs = (t0 - promptStart).inWholeMilliseconds.coerceAtLeast(0L)
                        val schedule = if (deltaMs < 100L) AdapterFastCancelBackoffMs else AdapterSteadyCancelBackoffMs
                        var slot = 0
                        while (slot < schedule.size && terminal == null && !timedOut) {
                            val elapsed = t0.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)
                            if (elapsed >= AdapterCancelTotalBudgetMs) break
                            if (slot > 0) {
                                val waitMs = (schedule[slot] - elapsed).coerceAtLeast(0L)
                                if (waitMs > 0L) delay(minOf(waitMs, AdapterCancelTotalBudgetMs - elapsed))
                            }
                            if (terminal != null || timedOut || !canPreempt()) return@collect
                            if (slot >= 1 && !quarantinedBeforeResend) {
                                onQuarantineRequired()
                                quarantinedBeforeResend = true
                            }
                            val seq = slot + 1
                            val status = client.cancelPrompt(
                                binding = binding,
                                cancelSeq = seq,
                                cancelUnfencedConfirmed = quarantinedBeforeResend,
                            )
                            if (status == AcpLocalCancelStatus.IgnoredNotReady && slot == 0) {
                                delay(minOf(AdapterCancelNotReadyRetryMs, (AdapterCancelTotalBudgetMs - t0.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L)))
                                continue
                            }
                            if (status == AcpLocalCancelStatus.Entered) {
                                cancelWritesEntered = maxOf(cancelWritesEntered, seq)
                            }
                            if (status == AcpLocalCancelStatus.IgnoredSealed ||
                                status == AcpLocalCancelStatus.RejectedNeedsFence ||
                                status == AcpLocalCancelStatus.Stale
                            ) {
                                break
                            }
                            slot++
                        }
                    }
                }
                try {
                    readerJob.join()
                } finally {
                    budgetTimerJob?.cancel()
                    cancelJob.cancel()
                    assembler.reset()
                }
            }
        } catch (cancelled: CancellationException) {
            if (!budgetExpired.isCompleted) {
                withContext(NonCancellable) {
                    if (terminal == null && cancelWritesEntered == 0) {
                        withTimeoutOrNull(AdapterCancelWriteTimeoutMs) {
                            if (canSendStopCancel() && currentCoroutineContext().isActive) {
                                client.cancelPrompt(
                                    binding = binding,
                                    cancelSeq = 1,
                                    cancelUnfencedConfirmed = false,
                                    allowCancellingPhase = true,
                                )
                            }
                        }
                    }
                    if (terminal == null) remoteContextRegistry.invalidate(binding)
                    client.release(binding.call, binding.attachmentGeneration, retireAfterUse = terminal == null)
                }
                throw cancelled
            }
        }
        if (timedOut && terminal == null) {
            withContext(NonCancellable) {
                remoteContextRegistry.invalidate(binding)
                client.release(binding.call, binding.attachmentGeneration, retireAfterUse = true)
            }
            return AcpPromptOutcome.TimedOut(
                externalSessionId = binding.externalSessionId,
                quarantined = quarantinedBeforeResend,
                disconnectedUnexpectedly = false,
            )
        }

        return when (val finalEvent = terminal) {
            is AcpLocalCallEvent.NotAttempted -> AcpPromptOutcome.NotSent
            is AcpLocalCallEvent.Completed -> {
                val totalCancels = maxOf(cancelWritesEntered, finalEvent.cancelWritesEntered)
                val dirty = finalEvent.dirtyCancelExit ||
                    quarantinedBeforeResend ||
                    totalCancels >= 2 ||
                    (totalCancels >= 1 && finalEvent.result.stopReason != "cancelled")
                AcpPromptOutcome.Completed(
                    result = finalEvent.result,
                    preemptionWon = preemptionWon,
                    cancelWritesEntered = totalCancels,
                    dirtyCancelExit = dirty,
                    quarantinedBeforeResend = quarantinedBeforeResend,
                    disconnectedUnexpectedly = false,
                )
            }
            is AcpLocalCallEvent.Failed -> {
                val rpcCode = finalEvent.rpcCode
                val rpcMessage = finalEvent.rpcMessage
                if (rpcCode != null && rpcMessage != null) {
                    val data = finalEvent.rpcDataJson?.let { raw ->
                        runCatching { AcpContractJson.parseToJsonElement(raw) }.getOrNull()
                    }
                    throw AcpRpcException(rpcCode, rpcMessage, data)
                }
                throw IllegalStateException("ACP prompt failed (${finalEvent.stage}): ${finalEvent.message}")
            }
            is AcpLocalCallEvent.Interrupted ->
                throw IllegalStateException("ACP prompt interrupted: ${finalEvent.message}")
            null -> AcpPromptOutcome.TimedOut(
                externalSessionId = binding.externalSessionId,
                quarantined = quarantinedBeforeResend,
                disconnectedUnexpectedly = false,
            )
            else -> throw IllegalStateException("Unexpected non-terminal ACP event: $finalEvent")
        }
    }

    suspend fun executeNativeCompact(
        binding: AcpCallBinding,
        commitIntent: AcpPromptCommitIntent,
        commit: AcpPromptCommit,
        onConfigObserved: suspend (List<AcpConfigOption>) -> Unit = {},
    ): AcpV1PromptResult {
        val stageId = "compact-${UUID.randomUUID()}"
        check(client.recordCommitIntent(binding, commitIntent)) { "Could not record ACP compact intent." }
        check(client.recordCommitted(binding, commit)) { "Could not record ACP compact commit." }
        check(
            client.authorizePrompt(
                binding = binding,
                stageId = stageId,
                commit = commit,
                writeTimeoutMs = MaxAcpLocalOperationTimeoutMillis,
                isCompact = true,
            ),
        ) { "Could not authorize ACP native /compact." }
        val assembler = AcpLocalCallEventAssembler(binding) { ackedChunks ->
            client.ackEvents(binding, ackedChunks)
        }
        var terminal: AcpLocalCallEvent? = null
        try {
            client.observeEventChunks(binding).collect { chunk ->
                val event = assembler.accept(chunk) ?: return@collect
                when (event) {
                    is AcpLocalCallEvent.ConfigObserved -> onConfigObserved(event.options)
                    is AcpLocalCallEvent.Completed,
                    is AcpLocalCallEvent.NotAttempted,
                    is AcpLocalCallEvent.Failed,
                    is AcpLocalCallEvent.Interrupted,
                    -> terminal = event
                    is AcpLocalCallEvent.SessionUpdate,
                    is AcpLocalCallEvent.SessionUpdateBatch,
                    is AcpLocalCallEvent.CompactSupport,
                    -> Unit
                }
            }
            if (terminal == null) terminal = assembler.finishStream()
        } finally {
            assembler.reset()
        }
        return when (val finalEvent = terminal) {
            is AcpLocalCallEvent.Completed -> finalEvent.result
            is AcpLocalCallEvent.Failed -> {
                val rpcCode = finalEvent.rpcCode
                val rpcMessage = finalEvent.rpcMessage
                if (rpcCode != null && rpcMessage != null) {
                    val data = finalEvent.rpcDataJson?.let { raw ->
                        runCatching { AcpContractJson.parseToJsonElement(raw) }.getOrNull()
                    }
                    throw AcpRpcException(rpcCode, rpcMessage, data)
                }
                throw IllegalStateException("ACP /compact failed (${finalEvent.stage}): ${finalEvent.message}")
            }
            is AcpLocalCallEvent.NotAttempted ->
                throw RecoverableTurnInterruptionException("ACP /compact not attempted: ${finalEvent.message}")
            is AcpLocalCallEvent.Interrupted ->
                throw RecoverableTurnInterruptionException("ACP /compact interrupted: ${finalEvent.message}")
            else -> throw RecoverableTurnInterruptionException("ACP /compact ended without a terminal event.")
        }
    }

    suspend fun release(binding: AcpCallBinding, retireAfterUse: Boolean = false) {
        if (retireAfterUse) remoteContextRegistry.invalidate(binding)
        client.release(binding.call, binding.attachmentGeneration, retireAfterUse)
    }

    suspend fun clearSettledCall(call: AcpCallIdentity): Boolean =
        client.clearSettledCall(call)

    /**
     * Checks both [MaxAcpLocalStagePayloadBytes] (staged JSON array) and [AcpStreamMaxLineBytes]
     * (worst-case Daemon `session/prompt` JSON-RPC line including [reservedPrefixParts]).
     */
    fun fitsPromptBudget(
        externalSessionId: String,
        reservedPrefixParts: List<AcpPromptPart>,
        candidateParts: List<AcpPromptPart>,
        maxStageBytes: Int = MaxAcpLocalStagePayloadBytes,
        maxLineBytes: Int = AcpStreamMaxLineBytes,
    ): Boolean {
        if (candidateParts.isEmpty()) return false
        val remaining = remainingPromptPartBytes(
            externalSessionId = externalSessionId,
            reservedPrefixParts = reservedPrefixParts,
            fixedParts = candidateParts.subList(0, candidateParts.size - 1),
            maxStageBytes = maxStageBytes,
            maxLineBytes = maxLineBytes,
        )
        return remaining >= 0L && encodedPromptPartBytes(candidateParts.last()).toLong() <= remaining
    }

    /**
     * Returns the remaining encoded UTF-8 JSON bytes available for one additional prompt part after
     * reserving [reservedPrefixParts] and [fixedParts], or `-1` when fixed content already exceeds
     * [maxStageBytes] or [maxLineBytes].
     */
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
        var lineBytes = basePromptRequestBytes(externalSessionId) +
            (reservedPrefixParts.size + fixedParts.size).toLong()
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

    private fun basePromptRequestBytes(externalSessionId: String): Long {
        val baseRequest = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", WorstCasePromptRpcId)
            put("method", "session/prompt")
            put("params", buildJsonObject {
                put("sessionId", externalSessionId)
                put("prompt", JsonArray(emptyList()))
            })
        }
        return AcpContractJson.encodeToString(JsonObject.serializer(), baseRequest)
            .encodeToByteArray().size.toLong()
    }

    private fun encodePromptPartJson(part: AcpPromptPart): JsonObject = buildJsonObject {
        when (part) {
            is AcpPromptPart.Text -> {
                put("type", "text")
                put("text", part.text)
            }
            is AcpPromptPart.Image -> {
                put("type", "image")
                put("data", part.dataBase64)
                put("mimeType", part.mimeType)
            }
        }
    }

    internal fun encodedPromptPartBytes(part: AcpPromptPart): Int =
        AcpContractJson.encodeToString(JsonObject.serializer(), encodePromptPartJson(part)).encodeToByteArray().size

    private fun encodePromptParts(parts: List<AcpPromptPart>): ByteArray {
        val array: JsonArray = buildJsonArray {
            for (part in parts) add(encodePromptPartJson(part))
        }
        return AcpContractJson.encodeToString(JsonArray.serializer(), array).encodeToByteArray()
    }
}
