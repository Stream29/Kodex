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

/**
 * Result of one native ACP `/compact` attempt on a held Daemon attachment.
 *
 * The [AcpPromptCommit] passed to [AcpLocalCallClient] is strictly a transport call-ledger
 * authorization placeholder and is NEVER a persisted PostgreSQL `Continuation.Acp` (`C`) cursor.
 * Only [CompletedEndTurn] — observed from this exact attempt with `stopReason == "end_turn"`,
 * zero cancel writes, non-dirty exit, and active turn ownership verified before authorization
 * and after completion — authorizes restoring `K` in the manual compaction transaction.
 */
internal sealed interface AcpNativeCompactOutcome {
    val wireSendEntered: Boolean

    val canRestoreCursor: Boolean
        get() = this is CompletedEndTurn

    val canClearSettledCall: Boolean
        get() = this !is Unconfirmed

    data class CompletedEndTurn(
        val binding: AcpCallBinding,
        val result: AcpV1PromptResult,
    ) : AcpNativeCompactOutcome {
        init {
            require(result.stopReason == "end_turn") {
                "CompletedEndTurn requires stopReason == 'end_turn' (got '${result.stopReason}')."
            }
        }

        override val wireSendEntered: Boolean = true
    }

    data class NotSent(
        val stage: String,
        val reason: String,
    ) : AcpNativeCompactOutcome {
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

    data class Unconfirmed(
        val reason: String,
        val cause: Throwable? = null,
    ) : AcpNativeCompactOutcome {
        override val wireSendEntered: Boolean = true
    }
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
    @Volatile var remoteConfigMutated: Boolean = false
        private set
    @Volatile var dirty: Boolean = false
        private set
    @Volatile var remoteOutcomeUnknown: Boolean = false
        private set
    @Volatile var retired: Boolean = false
        private set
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

    val shouldRetireOnAbort: Boolean
        get() = dirty || origin == AcpLocalLeaseOrigin.Created

    val canClearSettledCall: Boolean
        get() = !remoteOutcomeUnknown

    val doNotReattachSameSession: Boolean
        get() = dirty

    internal fun markRemoteConfigMutated() {
        remoteConfigMutated = true
    }

    internal fun markDirty() {
        dirty = true
    }

    internal fun markUnknownRemoteOutcome() {
        dirty = true
        remoteOutcomeUnknown = true
    }

    internal fun markRetired() {
        dirty = true
        retired = true
    }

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

    /**
     * Applies the ordered config plan over the held Daemon lease during real attach, skipping
     * already-matching observed values.
     *
     * - [beforeFirstRemoteWrite] runs at most once, immediately before the first actual remote
     *   `session/set_config_option` write (never invoked when all options already match).
     * - Every required option (`entry.required(isAgy)`) written remotely must return a non-blank
     *   fresh matching echo (`freshObservedValue == targetValue`), and every required option in
     *   the plan must align with the final observed options before returning.
     * - Any mismatch, missing fresh echo, lost reply/timeout, disconnect, stale outcome, or
     *   post-mutation failure retires [held] immediately (`retireAfterUse = true`) so it cannot be
     *   reused or reattached; unsettled/unknown writes also mark [HeldLocalAcpSession.remoteOutcomeUnknown]
     *   so callers do NOT clear the Redis call ledger.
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
        writeTimeoutMs: Long = LiveConfigWriteTimeoutMs,
        beforeFirstRemoteWrite: suspend () -> Unit = {},
        beforeWrite: suspend () -> Unit = {},
        afterWriteCheck: () -> Unit = {},
        isEnvStillOnline: () -> Boolean = { true },
    ): Boolean {
        check(!held.dirty && !held.retired) {
            "Cannot apply ACP config plan on a dirty or retired attachment for client '${held.client.id}'."
        }
        val boundedTimeoutMs = writeTimeoutMs.coerceIn(1L, MaxAcpLocalOperationTimeoutMillis)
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
        var firstRemoteWritePrepared = false
        val freshEchoedValues = linkedMapOf<String, String>()

        suspend fun failAndRetireIfNeeded(
            dirty: Boolean,
            unknownOutcome: Boolean,
            failure: Throwable,
        ): Nothing {
            if (dirty || unknownOutcome || held.remoteConfigMutated) {
                retireAttachment(held, unknownOutcome = unknownOutcome, primaryFailure = failure)
            }
            throw failure
        }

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
                        val rejection = buildConfigOptionRejection(
                            operation, held.client, source, cfgId, targetValue, observedValue, availableChoices,
                            "Target value for ACP config option '$cfgId' must not be blank.",
                        )
                        failAndRetireIfNeeded(dirty = held.remoteConfigMutated, unknownOutcome = false, failure = rejection)
                    }
                    continue
                }
                if (entry.unavailable(isAgy, availableChoices)) {
                    if (mustFail) {
                        val rejection = buildConfigOptionRejection(
                            operation, held.client, source, cfgId, targetValue, observedValue, availableChoices,
                            "Target value '$targetValue' for ACP config option '$cfgId' is not in available choices.",
                        )
                        failAndRetireIfNeeded(dirty = held.remoteConfigMutated, unknownOutcome = false, failure = rejection)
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
                try {
                    requireAgyActiveModelReady(
                        held.client, held.binding.externalSessionId, held.configOptions,
                        modelEntry?.value, modelEntry?.source, operation,
                    )
                } catch (failure: Throwable) {
                    failAndRetireIfNeeded(dirty = true, unknownOutcome = false, failure = failure)
                }
                verifiedModelForDependents = true
            }
            try {
                beforeWrite()
                currentCoroutineContext().ensureActive()
                afterWriteCheck()
                if (!firstRemoteWritePrepared) {
                    beforeFirstRemoteWrite()
                    firstRemoteWritePrepared = true
                    currentCoroutineContext().ensureActive()
                    afterWriteCheck()
                }
            } catch (failure: Throwable) {
                failAndRetireIfNeeded(
                    dirty = held.remoteConfigMutated || firstRemoteWritePrepared,
                    unknownOutcome = false,
                    failure = failure,
                )
            }

            var timedOutOnline = false
            val writeResult: AcpLocalConfigOutcome? = try {
                withTimeoutOrNull(boundedTimeoutMs) {
                    writeConfig(held.binding, cfgId, targetValue, boundedTimeoutMs)
                }.also { result ->
                    if (result == null) timedOutOnline = isEnvStillOnline()
                }
            } catch (failure: Throwable) {
                held.markRemoteConfigMutated()
                retireAttachment(held, unknownOutcome = true, primaryFailure = failure)
                throw failure
            }

            if (writeResult == null) {
                held.markRemoteConfigMutated()
                val onlineAtTimeout = timedOutOnline && isEnvStillOnline()
                val timeoutFailure: Throwable = if (onlineAtTimeout) {
                    buildAttachFailure(
                        operation, "config_option:$cfgId", held.client,
                        "timed out waiting for config option '$cfgId' write after $boundedTimeoutMs ms",
                        retryable = false,
                    )
                } else {
                    RecoverableTurnInterruptionException(
                        "ACP disconnected during config option '$cfgId' write.",
                    )
                }
                retireAttachment(held, unknownOutcome = true, primaryFailure = timeoutFailure)
                currentCoroutineContext().ensureActive()
                throw timeoutFailure
            }

            when (writeResult) {
                is AcpLocalConfigOutcome.Succeeded -> {
                    held.markRemoteConfigMutated()
                    held.configOptions = writeResult.options
                    held.configRev = maxOf(held.configRev, writeResult.configRev)
                    publishConfig(held)
                    try {
                        afterWriteCheck()
                    } catch (failure: Throwable) {
                        retireAttachment(held, unknownOutcome = false, primaryFailure = failure)
                        throw failure
                    }
                    wroteOption = true
                    val freshObserved = writeResult.freshObservedValue?.takeIf(String::isNotBlank)
                    val latestChoices = held.configOptions.lastOrNull { it.id == cfgId }?.validChoiceValues().orEmpty()
                    val optionSnapshotValue = held.knownConfigValue(cfgId)
                    val snapshotContradicts = held.configOptions.isNotEmpty() && optionSnapshotValue != targetValue
                    if (mustFail) {
                        if (freshObserved == null) {
                            val rejection = buildConfigOptionRejection(
                                operation, held.client, source, cfgId, targetValue, null, latestChoices,
                                "ACP session did not return a fresh echo for config option '$cfgId': expected '$targetValue', observed '<none>'.",
                            )
                            retireAttachment(held, unknownOutcome = false, primaryFailure = rejection)
                            throw rejection
                        }
                        if (freshObserved != targetValue) {
                            val rejection = buildConfigOptionRejection(
                                operation, held.client, source, cfgId, targetValue, freshObserved, latestChoices,
                                "ACP session did not apply config option '$cfgId': expected '$targetValue', observed '$freshObserved'.",
                            )
                            retireAttachment(held, unknownOutcome = false, primaryFailure = rejection)
                            throw rejection
                        }
                        if (snapshotContradicts) {
                            val rejection = buildConfigOptionRejection(
                                operation, held.client, source, cfgId, targetValue, optionSnapshotValue, latestChoices,
                                "ACP session options snapshot did not confirm config option '$cfgId': expected '$targetValue', observed '${optionSnapshotValue ?: "<none>"}'.",
                            )
                            retireAttachment(held, unknownOutcome = false, primaryFailure = rejection)
                            throw rejection
                        }
                        freshEchoedValues[cfgId] = freshObserved
                    } else if (freshObserved == null || freshObserved != targetValue) {
                        AdapterLogger.warn {
                            redactMcpDiagnostic(
                                "ACP optional ${source.label} '$cfgId' did not confirm target '$targetValue' " +
                                    "(observed='${freshObserved ?: "<none>"}') for client '${held.client.id}'.",
                            ).withoutNul()
                        }
                    }
                }
                is AcpLocalConfigOutcome.Rejected -> {
                    val confirmedRpcRejection =
                        writeResult.stage == "set_config_option" && !writeResult.rpcCode.isNullOrBlank()
                    if (!confirmedRpcRejection) {
                        held.markRemoteConfigMutated()
                        val unknownFailure: Throwable = if (isEnvStillOnline()) {
                            buildAttachFailure(
                                operation,
                                "config_option:$cfgId",
                                held.client,
                                "config option '$cfgId' write outcome unknown (${writeResult.stage}): ${redactMcpDiagnostic(writeResult.message).withoutNul()}",
                                retryable = false,
                            )
                        } else {
                            RecoverableTurnInterruptionException(
                                "ACP disconnected during config option '$cfgId' write (${writeResult.stage}).",
                            )
                        }
                        retireAttachment(held, unknownOutcome = true, primaryFailure = unknownFailure)
                        throw unknownFailure
                    }
                    val rpcEx = AcpRpcException(writeResult.rpcCode.orEmpty(), writeResult.message)
                    if (isAgy && cfgId == "model") {
                        val latestCatalog = listModels(held.configOptions)
                        if (latestCatalog.isEmptyCatalog && isAgyModelParamRejection(rpcEx)) {
                            val canRetryFreshCreate =
                                !held.remoteConfigMutated && held.origin == AcpLocalLeaseOrigin.Created
                            val emptyFailure = buildEmptyModelCatalogFailure(
                                operation, held.client, held.binding.externalSessionId, latestCatalog,
                                retryable = canRetryFreshCreate, rpcCause = rpcEx,
                            )
                            retireAttachment(held, unknownOutcome = false, primaryFailure = emptyFailure)
                            throw emptyFailure
                        }
                    }
                    if (mustFail) {
                        val latestChoices = held.configOptions.lastOrNull { it.id == cfgId }?.validChoiceValues().orEmpty()
                        val rejection = buildConfigOptionRejection(
                            operation, held.client, source, cfgId, targetValue,
                            held.knownConfigValue(cfgId), latestChoices,
                            "ACP session rejected config option '$cfgId'.",
                            rpcCause = rpcEx,
                        )
                        retireAttachment(held, unknownOutcome = false, primaryFailure = rejection)
                        throw rejection
                    }
                    AdapterLogger.warn {
                        redactMcpDiagnostic(
                            "Ignoring unsupported ${source.label} '$cfgId' for client '${held.client.id}': ${formatMcpDiagnostic(rpcEx)}",
                        ).withoutNul()
                    }
                }
                AcpLocalConfigOutcome.Disconnected -> {
                    held.markRemoteConfigMutated()
                    val failure = RecoverableTurnInterruptionException("ACP environment disconnected during config write.")
                    retireAttachment(held, unknownOutcome = true, primaryFailure = failure)
                    throw failure
                }
                AcpLocalConfigOutcome.Stale -> {
                    held.markRemoteConfigMutated()
                    val failure = RecoverableTurnInterruptionException("ACP attachment is no longer active for config write.")
                    retireAttachment(held, unknownOutcome = true, primaryFailure = failure)
                    throw failure
                }
            }
        }

        for (entry in ordered) {
            if (!entry.required(isAgy)) continue
            val cfgId = entry.id
            val targetValue = entry.value
            val optionMeta = held.configOptions.lastOrNull { it.id == cfgId }
            val latestChoices = optionMeta?.validChoiceValues().orEmpty()
            val observedValue = if (held.configOptions.isNotEmpty()) {
                held.knownConfigValue(cfgId)
            } else {
                freshEchoedValues[cfgId]
            }
            if (entry.source != AcpConfigOptionSource.AgyFixedMode && entry.unavailable(isAgy, latestChoices)) {
                val rejection = buildConfigOptionRejection(
                    operation, held.client, entry.source, cfgId, targetValue, observedValue, latestChoices,
                    "Target value '$targetValue' for ACP config option '$cfgId' is not in available choices after applying config plan.",
                )
                failAndRetireIfNeeded(dirty = held.remoteConfigMutated || wroteOption, unknownOutcome = false, failure = rejection)
            }
            if (observedValue != targetValue) {
                val detail = if (observedValue == null) {
                    "ACP session did not confirm required config option '$cfgId': expected '$targetValue', observed '<none>'."
                } else {
                    "ACP session config option '$cfgId' does not match target after applying config plan: expected '$targetValue', observed '$observedValue'."
                }
                val rejection = buildConfigOptionRejection(
                    operation, held.client, entry.source, cfgId, targetValue, observedValue, latestChoices, detail,
                )
                failAndRetireIfNeeded(dirty = held.remoteConfigMutated || wroteOption, unknownOutcome = false, failure = rejection)
            }
        }

        if (isAgy && requireActiveModelAtEnd) {
            try {
                requireAgyActiveModelReady(
                    held.client, held.binding.externalSessionId, held.configOptions,
                    modelEntry?.value, modelEntry?.source, operation,
                )
            } catch (failure: Throwable) {
                failAndRetireIfNeeded(dirty = true, unknownOutcome = false, failure = failure)
            }
        }
        return wroteOption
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

    /**
     * Executes one native ACP `/compact` attempt on [held].
     *
     * [transportIntent] and [transportCommit] are transport-level call-ledger authorization
     * placeholders required by [AcpLocalCallClient] and are NOT a persisted PostgreSQL
     * `Continuation.Acp` (`C`) cursor. Only [AcpNativeCompactOutcome.CompletedEndTurn] — observed
     * from this exact attempt with `stopReason == "end_turn"`, zero cancel writes, non-dirty exit,
     * and active turn ownership verified before authorization and after completion — authorizes
     * restoring `K` in the manual compaction transaction.
     */
    suspend fun executeNativeCompact(
        held: HeldLocalAcpSession,
        transportIntent: AcpPromptCommitIntent,
        transportCommit: AcpPromptCommit,
        verifyOwnership: suspend () -> Unit,
        beforeAuthorize: suspend () -> Boolean = { true },
        onConfigObserved: suspend (List<AcpConfigOption>) -> Unit = {},
        writeTimeoutMs: Long = MaxAcpLocalOperationTimeoutMillis,
    ): AcpNativeCompactOutcome {
        if (held.dirty || held.retired) {
            return AcpNativeCompactOutcome.NotSent(
                stage = "attachment_dirty",
                reason = "ACP attachment is dirty or retired and cannot run native /compact.",
            )
        }
        if (!held.nativeCompact) {
            return AcpNativeCompactOutcome.NotSent(
                stage = "compact_unsupported",
                reason = "ACP session does not advertise native /compact.",
            )
        }
        currentCoroutineContext().ensureActive()
        verifyOwnership()
        if (!beforeAuthorize()) {
            return AcpNativeCompactOutcome.NotSent(
                stage = "before_authorize",
                reason = "ACP /compact authorization gate declined before dispatch.",
            )
        }

        val binding = held.binding
        val stageId = "compact-${UUID.randomUUID()}"
        val boundedTimeoutMs = writeTimeoutMs.coerceIn(1L, MaxAcpLocalOperationTimeoutMillis)
        if (!client.recordCommitIntent(binding, transportIntent)) {
            return AcpNativeCompactOutcome.NotSent(
                stage = "record_intent",
                reason = "Could not record ACP /compact transport intent.",
            )
        }
        if (!client.recordCommitted(binding, transportCommit)) {
            return AcpNativeCompactOutcome.NotSent(
                stage = "record_committed",
                reason = "Could not record ACP /compact transport placeholder.",
            )
        }
        currentCoroutineContext().ensureActive()
        verifyOwnership()
        if (!beforeAuthorize()) {
            return AcpNativeCompactOutcome.NotSent(
                stage = "before_authorize",
                reason = "ACP /compact authorization gate declined before dispatch.",
            )
        }

        val authorized = try {
            client.authorizePrompt(
                binding = binding,
                stageId = stageId,
                commit = transportCommit,
                writeTimeoutMs = boundedTimeoutMs,
                isCompact = true,
            )
        } catch (cancelled: CancellationException) {
            retireAttachment(held, unknownOutcome = true, primaryFailure = cancelled)
            throw cancelled
        } catch (failure: Exception) {
            retireAttachment(held, unknownOutcome = true, primaryFailure = failure)
            if (failure.isProviderWriteOwnershipLost()) throw failure
            return AcpNativeCompactOutcome.Unconfirmed(
                reason = "ACP /compact authorization outcome unknown: ${formatMcpDiagnostic(failure).withoutNul()}",
                cause = failure,
            )
        }
        if (!authorized) {
            return AcpNativeCompactOutcome.NotSent(
                stage = "authorize",
                reason = "Could not authorize ACP native /compact.",
            )
        }

        val assembler = AcpLocalCallEventAssembler(binding) { ackedChunks ->
            client.ackEvents(binding, ackedChunks)
        }
        var terminal: AcpLocalCallEvent? = null
        try {
            client.observeEventChunks(binding).collect { chunk ->
                val event = assembler.accept(chunk) ?: return@collect
                when (event) {
                    is AcpLocalCallEvent.ConfigObserved -> {
                        held.configOptions = event.options
                        held.configRev = maxOf(held.configRev, event.configRev)
                        onConfigObserved(event.options)
                    }
                    is AcpLocalCallEvent.CompactSupport -> {
                        held.nativeCompact = event.supported
                    }
                    is AcpLocalCallEvent.Completed,
                    is AcpLocalCallEvent.NotAttempted,
                    is AcpLocalCallEvent.Failed,
                    is AcpLocalCallEvent.Interrupted,
                    -> terminal = event
                    is AcpLocalCallEvent.SessionUpdate,
                    is AcpLocalCallEvent.SessionUpdateBatch,
                    -> Unit
                }
            }
            if (terminal == null) terminal = assembler.finishStream()
        } catch (cancelled: CancellationException) {
            if (!terminal.isProvablyNotSentCompactTerminal()) {
                retireAttachment(held, unknownOutcome = terminal == null, primaryFailure = cancelled)
            }
            throw cancelled
        } catch (failure: Exception) {
            if (failure.isProviderWriteOwnershipLost()) {
                if (!terminal.isProvablyNotSentCompactTerminal()) {
                    retireAttachment(held, unknownOutcome = terminal == null, primaryFailure = failure)
                }
                throw failure
            }
            if (!terminal.isProvablyNotSentCompactTerminal()) {
                retireAttachment(held, unknownOutcome = true, primaryFailure = failure)
                return AcpNativeCompactOutcome.Unconfirmed(
                    reason = "ACP /compact event stream failed: ${formatMcpDiagnostic(failure).withoutNul()}",
                    cause = failure,
                )
            }
        } finally {
            assembler.reset()
        }

        return when (val finalEvent = terminal) {
            is AcpLocalCallEvent.NotAttempted ->
                AcpNativeCompactOutcome.NotSent(
                    stage = finalEvent.stage,
                    reason = "ACP /compact not attempted (${finalEvent.stage}): ${finalEvent.message}",
                )
            is AcpLocalCallEvent.Completed -> {
                remoteContextRegistry.invalidate(held.attachmentKey)
                val cleanEndTurn =
                    finalEvent.result.stopReason == "end_turn" &&
                        finalEvent.cancelWritesEntered == 0 &&
                        !finalEvent.dirtyCancelExit
                if (!cleanEndTurn) {
                    retireAttachment(held, unknownOutcome = false)
                    AcpNativeCompactOutcome.Rejected(
                        reason = "ACP /compact did not finish cleanly with end_turn " +
                            "(stopReason=${finalEvent.result.stopReason.withoutNul()}, " +
                            "cancelWritesEntered=${finalEvent.cancelWritesEntered}, dirty=${finalEvent.dirtyCancelExit}).",
                        stopReason = finalEvent.result.stopReason,
                        cancelWritesEntered = finalEvent.cancelWritesEntered,
                        dirtyCancelExit = finalEvent.dirtyCancelExit,
                    )
                } else {
                    try {
                        currentCoroutineContext().ensureActive()
                        verifyOwnership()
                    } catch (failure: Throwable) {
                        retireAttachment(held, unknownOutcome = false, primaryFailure = failure)
                        throw failure
                    }
                    AcpNativeCompactOutcome.CompletedEndTurn(
                        binding = binding,
                        result = finalEvent.result,
                    )
                }
            }
            is AcpLocalCallEvent.Failed -> {
                val rpcCode = finalEvent.rpcCode
                val rpcMessage = finalEvent.rpcMessage
                if (!finalEvent.wireSendEntered && rpcCode == null) {
                    AcpNativeCompactOutcome.NotSent(
                        stage = finalEvent.stage,
                        reason = "ACP /compact failed before wire send (${finalEvent.stage}): ${finalEvent.message}",
                    )
                } else if (rpcCode != null && rpcMessage != null) {
                    val data = finalEvent.rpcDataJson?.let { raw ->
                        runCatching { AcpContractJson.parseToJsonElement(raw) }.getOrNull()
                    }
                    val rpcFailure = AcpRpcException(rpcCode, rpcMessage, data)
                    retireAttachment(held, unknownOutcome = false)
                    AcpNativeCompactOutcome.Rejected(
                        reason = "ACP /compact rejected by peer (${finalEvent.stage}): ${finalEvent.message}",
                        rpcFailure = rpcFailure,
                        cancelWritesEntered = finalEvent.cancelWritesEntered,
                        dirtyCancelExit = finalEvent.dirtyCancelExit,
                    )
                } else {
                    retireAttachment(held, unknownOutcome = true)
                    AcpNativeCompactOutcome.Unconfirmed(
                        reason = "ACP /compact failed after wire send (${finalEvent.stage}): ${finalEvent.message}",
                    )
                }
            }
            is AcpLocalCallEvent.Interrupted -> {
                if (!finalEvent.wireSendEntered) {
                    AcpNativeCompactOutcome.NotSent(
                        stage = "interrupted",
                        reason = "ACP /compact interrupted before wire send: ${finalEvent.message}",
                    )
                } else {
                    retireAttachment(held, unknownOutcome = true)
                    AcpNativeCompactOutcome.Unconfirmed(
                        reason = "ACP /compact interrupted after wire send: ${finalEvent.message}",
                    )
                }
            }
            else -> {
                retireAttachment(held, unknownOutcome = true)
                AcpNativeCompactOutcome.Unconfirmed(
                    reason = "ACP /compact ended without a terminal event.",
                )
            }
        }
    }

    suspend fun release(held: HeldLocalAcpSession, retireAfterUse: Boolean = false) {
        val effectiveRetire = retireAfterUse || held.dirty
        if (effectiveRetire) {
            held.markDirty()
            remoteContextRegistry.invalidate(held.binding)
        }
        if (held.retired) return
        client.release(held.binding.call, held.binding.attachmentGeneration, effectiveRetire)
        if (effectiveRetire) {
            held.markRetired()
        }
    }

    suspend fun release(binding: AcpCallBinding, retireAfterUse: Boolean = false) {
        if (retireAfterUse) remoteContextRegistry.invalidate(binding)
        client.release(binding.call, binding.attachmentGeneration, retireAfterUse)
    }

    suspend fun clearSettledCall(call: AcpCallIdentity): Boolean =
        client.clearSettledCall(call)

    /**
     * Clears the Redis call-ledger occupancy pin ONLY when no remote config write or `/compact`
     * on [held] ended with an unknown outcome. Returns `false` without clearing when unknown.
     */
    suspend fun clearSettledCallIfConfirmed(held: HeldLocalAcpSession): Boolean {
        if (!held.canClearSettledCall) return false
        return client.clearSettledCall(held.binding.call)
    }

    private suspend fun retireAttachment(
        held: HeldLocalAcpSession,
        unknownOutcome: Boolean,
        primaryFailure: Throwable? = null,
    ) {
        if (unknownOutcome) {
            held.markUnknownRemoteOutcome()
        } else {
            held.markDirty()
        }
        withContext(NonCancellable) {
            remoteContextRegistry.invalidate(held.binding)
            if (!held.retired) {
                try {
                    client.release(held.binding.call, held.binding.attachmentGeneration, retireAfterUse = true)
                    held.markRetired()
                } catch (cleanupFailure: Throwable) {
                    if (cleanupFailure is CancellationException) throw cleanupFailure
                    if (primaryFailure != null) {
                        primaryFailure.addSuppressedIfSafe(cleanupFailure)
                    } else {
                        AdapterLogger.debug(cleanupFailure) {
                            "Could not confirm ACP attachment retirement for client '${held.client.id}'."
                        }
                    }
                }
            }
        }
    }

    private fun AcpLocalCallEvent?.isProvablyNotSentCompactTerminal(): Boolean = when (this) {
        is AcpLocalCallEvent.NotAttempted -> true
        is AcpLocalCallEvent.Failed -> !wireSendEntered && rpcCode == null
        is AcpLocalCallEvent.Interrupted -> !wireSendEntered
        else -> false
    }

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
