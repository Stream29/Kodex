package io.github.stream29.kodex.acp.backend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

private val AcpHandleLogger = KotlinLogging.logger {}
private const val CancelWriteTimeoutMs = 3_000L
private const val CancelTotalBudgetMs = 8_000L
private const val MaxNormalizedAskCalls = 256
private val FastCancelBackoffMs = longArrayOf(0L, 100L, 600L, 1_800L)
private val SteadyCancelBackoffMs = longArrayOf(0L, 1_200L, 3_500L)

/**
 * Thrown when an online ACP prompt exceeds the cooperative cancellation response budget (8 s)
 * after durable quarantine and bridge retirement, and no ordinary control remains to drain.
 *
 * Deliberately NOT a [RecoverableTurnInterruptionException] and NOT matched by
 * [AcpBridgeHandle.isDisconnectError], so the turn runner settles a durable `StableError`
 * without triggering offline Watchdog recovery or launching a phantom follow-up prompt.
 */
public class AcpCancelTimeoutException(
    public val externalSessionId: String,
    message: String = "ACP cancellation for session '$externalSessionId' timed out after $CancelTotalBudgetMs ms.",
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

internal class AcpCancelWriteFailedException(
    public val externalSessionId: String,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

private class AcpCancelBudgetExpiredInternal : CancellationException("ACP cancellation budget expired.")

internal sealed interface AcpPromptOutcome {
    data object NotSent : AcpPromptOutcome

    data class Completed(
        val result: AcpV1PromptResult,
        val preemptionWon: Boolean,
        val cancelWritesEntered: Int,
        val dirtyCancelExit: Boolean,
        val quarantinedBeforeResend: Boolean,
        val disconnectedUnexpectedly: Boolean,
    ) : AcpPromptOutcome

    data class TimedOut(
        val externalSessionId: String,
        val quarantined: Boolean,
        val disconnectedUnexpectedly: Boolean,
    ) : AcpPromptOutcome
}

/** Thrown when the configured ACP client profile was deleted or cannot be resolved. */
public class AcpClientUnavailableException(
    public val clientConfigId: String,
    message: String = "ACP client profile '$clientConfigId' is unavailable.",
) : IllegalStateException(message)

/** Last reported option inventory for one external session, not the shared ACP client catalog. */
public data class AcpSessionConfigSnapshot(
    public val clientConfigId: String,
    public val cwd: String,
    public val externalSessionId: String,
    public val options: List<AcpConfigOption>,
) {
    /** Compare with a durable cursor already resolved for the current execution settings. */
    public fun matchesContinuation(cursor: ContinuationCursor.Acp?): Boolean =
        cursor != null && clientConfigId == cursor.clientConfigId && cwd == cursor.cwd.path &&
            externalSessionId == cursor.externalSessionId
}

/** Thrown when the remote environment hosting an ACP client is temporarily offline or disconnected. */
public class AcpEnvironmentOfflineException(
    public val environmentId: String,
    message: String = "Environment '$environmentId' is offline.",
    cause: Throwable? = null,
) : RecoverableTurnInterruptionException(message, cause)

/** Outcome of attaching or opening an ACP external session on [AcpBridgeHandle]. */
public sealed interface AcpAttachResult {
    public val externalSessionId: String
    public val configOptions: List<AcpConfigOption>

    public data class Reused(
        override val externalSessionId: String,
        override val configOptions: List<AcpConfigOption>,
    ) : AcpAttachResult

    public data class Resumed(
        override val externalSessionId: String,
        override val configOptions: List<AcpConfigOption>,
    ) : AcpAttachResult

    public data class Created(
        override val externalSessionId: String,
        override val configOptions: List<AcpConfigOption>,
        public val systemPromptAppendApplied: Boolean,
    ) : AcpAttachResult

    public data class ExternalMissing(
        override val externalSessionId: String,
        public val cause: AcpRpcException,
    ) : AcpAttachResult {
        override val configOptions: List<AcpConfigOption> = emptyList()
    }
}

/** A single reusable ACP binding; the registry owns its lifetime independently of Agent residency. */
public class AcpBridgeHandle(
    private val scope: CoroutineScope,
    private val agentId: AgentId?,
    private val configService: AcpClientConfigService,
    private val envProvider: AcpEnvironmentBridgeProvider,
    private val injectKodexSystemPrompt: Boolean = true,
    private val loadAgentPath: suspend () -> List<Int> = { listOfNotNull(agentId?.value) },
    private val registryManaged: Boolean = false,
    private val expectedGeneration: Long? = null,
    private val monotonicTimeMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : AutoCloseable {
    private val mutex = Mutex()
    // The RPC reader must not wait for the operation mutex: it delivers the responses its owner awaits.
    private val attachmentStateLock = Any()

    // Kept independently of the attached external session: a launched process can call the
    // backend while initialize/session-resume is still in flight.
    private class Process(
        val environmentId: String,
        var generation: Long?,
        val invocationId: String?,
        var attachJob: Job?,
    ) {
        var transport: AcpTransport? = null
        val disconnectedDuringOpen = mutableSetOf<Long>()
    }

    private class AttachRetired(val interruption: RecoverableTurnInterruptionException) :
        CancellationException(interruption.message) {
        init { initCause(interruption) }
    }

    private var process: Process? = null
    private var retired = false
    private val normalizedAskCalls = LinkedHashSet<Pair<String, String>>()

    private class LiveAttachment(
        val client: AcpClientConfig,
        val generation: Long,
        val cwd: String,
        val externalSessionId: String,
        val bridge: AcpV1Bridge,
        val identity: Any,
    ) {
        var plannedRetirement: Boolean = false
        var disconnectedUnexpectedly: Boolean = false
        var activePromptGate: AcpV1Bridge.PromptRpcGate? = null
    }

    private class ActiveUpdateHandler(
        val attachmentIdentity: Any?,
        val gate: AcpV1Bridge.PromptRpcGate?,
        val handler: suspend (AcpV1SessionUpdate) -> Unit,
    )

    @Volatile
    private var attachment: LiveAttachment? = null

    private var lastDisconnect: Pair<String, Throwable>? = null

    private var activeUpdateHandler: ActiveUpdateHandler? = null

    private val mutableSessionConfig = MutableStateFlow<AcpSessionConfigSnapshot?>(null)
    public val sessionConfig: StateFlow<AcpSessionConfigSnapshot?> = mutableSessionConfig.asStateFlow()

    internal fun hasNormalizedAskCall(externalSessionId: String, callId: String): Boolean =
        synchronized(attachmentStateLock) { (externalSessionId to callId) in normalizedAskCalls }

    internal fun markNormalizedAskCall(externalSessionId: String, callId: String) {
        synchronized(attachmentStateLock) {
            normalizedAskCalls.add(externalSessionId to callId)
            if (normalizedAskCalls.size > MaxNormalizedAskCalls) normalizedAskCalls.remove(normalizedAskCalls.first())
        }
    }

    public fun setUpdateHandler(handler: (suspend (AcpV1SessionUpdate) -> Unit)?) {
        synchronized(attachmentStateLock) {
            if (handler == null) {
                if (activeUpdateHandler?.gate == null) activeUpdateHandler = null
            } else {
                activeUpdateHandler = ActiveUpdateHandler(attachmentIdentity = null, gate = null, handler = handler)
            }
        }
    }

    private fun registerPromptUpdateHandler(
        identity: Any,
        gate: AcpV1Bridge.PromptRpcGate,
        handler: suspend (AcpV1SessionUpdate) -> Unit,
    ) {
        synchronized(attachmentStateLock) {
            activeUpdateHandler = ActiveUpdateHandler(identity, gate, handler)
        }
        gate.setOnCloseHandler {
            synchronized(attachmentStateLock) {
                if (activeUpdateHandler?.gate === gate) activeUpdateHandler = null
            }
        }
    }

    private fun clearPromptUpdateHandler(gate: AcpV1Bridge.PromptRpcGate) {
        synchronized(attachmentStateLock) {
            if (activeUpdateHandler?.gate === gate) activeUpdateHandler = null
        }
    }

    internal fun currentAttachmentIdentity(externalSessionId: String): Any? =
        synchronized(attachmentStateLock) {
            attachment?.takeIf { it.externalSessionId == externalSessionId && isAttachmentCurrent(it) }?.identity
        }

    internal fun closeAttachmentIfMatches(expectedIdentity: Any?, planned: Boolean) {
        if (expectedIdentity == null) return
        closeAttachmentLocked(expectedIdentity = expectedIdentity, planned = planned)
    }

    private fun publishConfig(active: LiveAttachment, options: List<AcpConfigOption>) {
        mutableSessionConfig.value = AcpSessionConfigSnapshot(
            active.client.id, active.cwd, active.externalSessionId,
            filterVisibleAcpConfigOptions(options, isAgyCommand(active.client.command)),
        )
    }

    public val isAttached: Boolean
        get() = attachment?.let { isAttachmentCurrent(it) } == true

    internal fun isAttachedTo(client: AcpClientConfig, cwd: AgentCwd, externalSessionId: String): Boolean =
        attachment?.let {
            it.client.id == client.id &&
                it.client.launchKey() == client.launchKey() &&
                it.client.environmentId == cwd.environmentId &&
                it.cwd == cwd.path &&
                it.externalSessionId == externalSessionId &&
                isAttachmentCurrent(it)
        } == true

    internal suspend fun closeIfLaunchKeyMismatched(client: AcpClientConfig) {
        mutex.withLock {
            val active = attachment ?: return@withLock
            if (active.client.id == client.id && active.client.launchKey() != client.launchKey()) {
                closeAttachmentLocked(planned = true)
            }
        }
    }

    internal fun currentSessionConfig(
        clientConfigId: String,
        cwd: AgentCwd,
        expectedLaunchKey: AcpLaunchKey,
    ): AcpSessionConfigSnapshot? {
        val (active, snapshot) = synchronized(attachmentStateLock) {
            (attachment ?: return null) to mutableSessionConfig.value
        }
        return snapshot?.takeIf {
            active.client.id == clientConfigId &&
                active.client.launchKey() == expectedLaunchKey &&
                active.client.environmentId == cwd.environmentId &&
                active.cwd == cwd.path &&
                isAttachmentCurrent(active)
        }
    }

    /** Whether the attached ACP session advertised the standard native `/compact` command. */
    public val supportsNativeCompact: Boolean
        get() = attachment
            ?.takeIf { isAttachmentCurrent(it) }
            ?.bridge
            ?.supportsSlashCommand("compact") == true

    public fun ensureEnvironmentOnline(clientConfig: AcpClientConfig): Unit {
        envProvider.requireOnlineEnvironment(clientConfig.environmentId)
    }

    public suspend fun ensureAttached(
        clientConfig: AcpClientConfig,
        cwd: String,
        expectedExternalSessionId: String?,
        configOverrides: Map<String, String>,
        newSessionHistoryPrompt: String? = null,
    ): AcpAttachResult = try {
        mutex.withLock {
            coroutineScope {
                attach(clientConfig, cwd, expectedExternalSessionId, configOverrides, newSessionHistoryPrompt)
            }
        }
    } catch (retired: AttachRetired) {
        currentCoroutineContext().ensureActive()
        throw retired.interruption
    }

    private suspend fun attach(
        clientConfig: AcpClientConfig,
        cwd: String,
        expectedExternalSessionId: String?,
        configOverrides: Map<String, String>,
        newSessionHistoryPrompt: String?,
    ): AcpAttachResult {
        val env = envProvider.requireOnlineEnvironment(clientConfig.environmentId)
        if (expectedGeneration != null && env.generation != expectedGeneration) {
            throw AcpEnvironmentOfflineException(clientConfig.environmentId, "The ACP environment connection changed.")
        }
        val current = attachment
        if (current != null &&
            isAttachmentCurrent(current) &&
            current.client.id == clientConfig.id &&
            current.client.launchKey() == clientConfig.launchKey() &&
            current.cwd == cwd &&
            expectedExternalSessionId != null &&
            current.externalSessionId == expectedExternalSessionId
        ) {
            val options = reconcileConfigOverrides(current, configOverrides) {}
            return AcpAttachResult.Reused(current.externalSessionId, options)
        }

        closeAttachmentLocked(planned = true)

        val attempt = Process(
            environmentId = clientConfig.environmentId,
            generation = env.generation,
            invocationId = if (registryManaged && agentId != null) UUID.randomUUID().toString() else null,
            attachJob = currentCoroutineContext()[Job],
        )
        synchronized(attachmentStateLock) {
            if (retired) throw RecoverableTurnInterruptionException("ACP bridge has been retired.")
            process = attempt
        }
        val systemPromptAppend: String?
        val (generation, transport) = try {
            systemPromptAppend = if (injectKodexSystemPrompt) renderAcpSystemPromptAppend(loadAgentPath()) else null
            val invocationId = attempt.invocationId
            if (agentId != null && invocationId != null) {
                envProvider.openTransport(clientConfig.environmentId, clientConfig.command, clientConfig.args, agentId, invocationId)
            } else {
                envProvider.openTransport(clientConfig.environmentId, clientConfig.command, clientConfig.args, agentId)
            }
        } catch (cancelled: CancellationException) {
            closeAttachmentLocked(expectedProcess = attempt)
            throw cancelled
        } catch (failure: Throwable) {
            closeAttachmentLocked(expectedProcess = attempt)
            if (isRecoverableConnectionFailure(clientConfig.environmentId, failure, transportOpen = false)) {
                throw AcpEnvironmentOfflineException(
                    environmentId = clientConfig.environmentId,
                    message = failure.message ?: "ACP environment '${clientConfig.environmentId}' disconnected while opening transport.",
                    cause = failure,
                )
            }
            throw failure
        }
        val accepted = synchronized(attachmentStateLock) {
            if (process !== attempt || generation in attempt.disconnectedDuringOpen ||
                (attempt.generation != null && attempt.generation != generation)
            ) false else {
                attempt.generation = generation
                attempt.transport = transport
                true
            }
        }
        if (!accepted) {
            closeTransport(transport)
            closeAttachmentLocked(expectedProcess = attempt)
            currentCoroutineContext().ensureActive()
            throw AcpEnvironmentOfflineException(clientConfig.environmentId, "The ACP environment connection changed.")
        }
        val identity = Any()
        val bridge = AcpV1Bridge(
            scope = scope,
            transport = transport,
            onConfigOptions = { sid, options ->
                synchronized(attachmentStateLock) {
                    val active = attachment
                    if (active != null && active.identity === identity && active.externalSessionId == sid) {
                        publishConfig(active, options)
                    }
                }
            },
            onSessionUpdate = { update ->
                val handler = synchronized(attachmentStateLock) {
                    val active = attachment
                    val registered = activeUpdateHandler
                    val matchesAttachment = active != null && active.identity === identity &&
                        active.externalSessionId == update.externalSessionId
                    val matchesRegistration = registered != null &&
                        (registered.attachmentIdentity == null || registered.attachmentIdentity === identity) &&
                        (registered.gate == null || !registered.gate.isSealed())
                    if (matchesAttachment && matchesRegistration) registered.handler else null
                }
                if (handler != null) {
                    try {
                        handler.invoke(update)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        AcpHandleLogger.warn(failure) { "Could not apply ACP ${update.updateType} update." }
                    }
                }
            },
        )
        // The reader must publish the transport cause before attachment cleanup runs.
        bridge.onReaderEnd { closeAttachmentLocked(expectedProcess = attempt, transportAlreadyClosed = true) }
        val isAgy = isAgyCommand(clientConfig.command)
        try {
            val opened = if (expectedExternalSessionId == null) {
                val append = listOfNotNull(systemPromptAppend, newSessionHistoryPrompt)
                    .takeIf { it.isNotEmpty() }?.joinToString("\n\n")
                bridge.newSession(cwd, append)
            } else {
                try {
                    bridge.resumeSession(expectedExternalSessionId, cwd, systemPromptAppend)
                } catch (failure: AcpRpcException) {
                    if (!isExternalMissingError(failure)) throw failure
                    bridge.closeWithCause(failure)
                    closeAttachmentLocked(expectedProcess = attempt, planned = true, transportAlreadyClosed = true)
                    return AcpAttachResult.ExternalMissing(expectedExternalSessionId, failure)
                }
            }
            val mergedOverrides = buildMap {
                if (expectedExternalSessionId == null) putAll(clientConfig.defaults)
                putAll(configOverrides)
                if (isAgy) put("mode", "accept-edits")
            }
            for ((cfgId, value) in mergedOverrides) {
                val isPersistedOverride = cfgId in configOverrides && !(isAgy && cfgId == "mode")
                val currentValue = bridge.knownConfigOptionValue(opened.externalSessionId, cfgId)
                if (currentValue == value) continue
                val writeOutcome = try {
                    bridge.setConfigOptionDetailed(opened.externalSessionId, cfgId, value)
                } catch (ex: AcpRpcException) {
                    if (isPersistedOverride) throw ex
                    AcpHandleLogger.warn(ex) { "Ignoring unsupported ACP default config $cfgId" }
                    continue
                }
                val freshObserved = writeOutcome.freshObservedValue
                if (freshObserved != null && freshObserved != value) {
                    if (isPersistedOverride) {
                        throw IllegalStateException(
                            "ACP session did not apply persisted config option '$cfgId': expected '$value', observed '$freshObserved'.",
                        )
                    }
                    AcpHandleLogger.warn {
                        "Ignoring ACP default config '$cfgId' mismatch: expected '$value', observed '$freshObserved'."
                    }
                }
            }
            val active = LiveAttachment(
                clientConfig, generation, cwd, opened.externalSessionId, bridge, identity,
            )
            val visible = synchronized(attachmentStateLock) {
                if (process !== attempt) {
                    throw AcpEnvironmentOfflineException(
                        clientConfig.environmentId, "ACP bridge disconnected while attaching.", bridge.transportFailure,
                    )
                }
                attachment = active
                lastDisconnect = null
                bridge.observedConfigOptions(active.externalSessionId)?.let { publishConfig(active, it) }
                sessionConfig.value?.options.orEmpty()
            }
            cacheOptions(clientConfig, visible)
            if (!isAttachmentCurrent(active)) {
                throw AcpEnvironmentOfflineException(
                    clientConfig.environmentId, "ACP bridge disconnected while attaching.", bridge.transportFailure,
                )
            }
            synchronized(attachmentStateLock) { attempt.attachJob = null }
            return if (expectedExternalSessionId == null) {
                AcpAttachResult.Created(active.externalSessionId, visible, opened.systemPromptAppendApplied)
            }
            else AcpAttachResult.Resumed(active.externalSessionId, visible)
        } catch (cancelled: CancellationException) {
            bridge.closeWithCause(cancelled)
            closeAttachmentLocked(expectedProcess = attempt, transportAlreadyClosed = true)
            throw cancelled
        } catch (failure: Throwable) {
            val transportOpen = bridge.isOpen
            bridge.closeWithCause(failure)
            closeAttachmentLocked(expectedProcess = attempt, transportAlreadyClosed = true)
            if (failure !is RecoverableTurnInterruptionException &&
                isRecoverableConnectionFailure(clientConfig.environmentId, failure, transportOpen = transportOpen)
            ) {
                throw AcpEnvironmentOfflineException(
                    environmentId = clientConfig.environmentId,
                    message = failure.message ?: "ACP bridge disconnected while attaching session.",
                    cause = failure,
                )
            }
            throw failure
        }
    }

    /**
     * Runs native ACP compaction in place. This deliberately does not close or recreate the
     * attachment: ACP returns an ordinary `end_turn` prompt result even when it emits no text.
     */
    public suspend fun compactNative(externalSessionId: String): AcpV1PromptResult {
        val active = mutex.withLock {
            attachment?.takeIf {
                it.externalSessionId == externalSessionId && isAttachmentCurrent(it)
            }
        } ?: throw attachmentInterrupted(externalSessionId)
        return try {
            active.bridge.compactNative(externalSessionId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (attachment !== active || !isAttachmentCurrent(active)) {
                throw attachmentInterrupted(externalSessionId, failure)
            }
            throw failure
        }
    }

    internal fun requireTransportReady(externalSessionId: String) {
        val active = synchronized(attachmentStateLock) {
            attachment?.takeIf { it.externalSessionId == externalSessionId && isAttachmentCurrent(it) }
        } ?: throw AcpPromptNotAttemptedException(
            "ACP bridge attachment '$externalSessionId' is not ready before sending prompt.",
            attachmentInterrupted(externalSessionId),
        )
        active.bridge.requireTransportReady()
    }

    internal suspend fun prompt(
        externalSessionId: String,
        parts: List<AcpPromptPart>,
        preemptingControlChanges: Flow<Unit>,
        beforePrompt: suspend () -> Boolean = { true },
        beforeSendFinalCheck: suspend () -> Boolean = { true },
        onSendEntered: () -> Unit = {},
        onUpdate: (suspend (AcpV1SessionUpdate) -> Unit)? = null,
        onQuarantineRequired: suspend () -> Unit = {},
        canSendStopCancel: suspend () -> Boolean = { true },
        canPreempt: suspend () -> Boolean,
    ): AcpPromptOutcome = coroutineScope {
        val (active, expectedProcess) = mutex.withLock {
            synchronized(attachmentStateLock) {
                val current = attachment?.takeIf {
                    it.externalSessionId == externalSessionId && isAttachmentCurrent(it)
                } ?: return@synchronized null
                current to process
            }
        } ?: throw attachmentInterrupted(externalSessionId)
        val expectedIdentity = active.identity

        var activeGate: AcpV1Bridge.PromptRpcGate? = null
        var observerJob: Job? = null
        var cancelWriterJob: Job? = null
        var budgetTimerJob: Job? = null
        val promptSendCompletedSignal = CompletableDeferred<Unit>()
        val triggerChannel = Channel<Unit>(Channel.CONFLATED)

        val promptState = object {
            @Volatile var tPromptMs: Long? = null
            @Volatile var t0Ms: Long? = null
            @Volatile var preemptionWon = false
            @Volatile var quarantinedBeforeResend = false
        }

        fun requireCurrentAttachment() {
            if (attachment !== active || active.identity !== expectedIdentity || !isAttachmentCurrent(active)) {
                val failure = attachmentInterrupted(externalSessionId, active.bridge.transportFailure)
                if (attachment === active) {
                    closeAttachmentLocked(expectedIdentity = expectedIdentity, expectedProcess = expectedProcess)
                }
                throw failure
            }
        }

        try {
            val fencedOutcome = active.bridge.promptFenced(
                externalSessionId = externalSessionId,
                parts = parts,
                gateLock = attachmentStateLock,
                onSendEntered = onSendEntered,
            ) { send, gate ->
                activeGate = gate
                synchronized(attachmentStateLock) {
                    requireCurrentAttachment()
                    active.activePromptGate = gate
                }
                if (!beforePrompt()) {
                    return@promptFenced false
                }
                if (onUpdate != null) {
                    registerPromptUpdateHandler(expectedIdentity, gate, onUpdate)
                }
                if (!beforeSendFinalCheck()) {
                    return@promptFenced false
                }
                requireCurrentAttachment()

                // Pre-arm replayable observer and single cancel writer before entering send().
                // Preemption winning during a slow sendLine records t0 and arms the 8 s budget,
                // while never injecting a cancel frame mid-line.
                observerJob = launch {
                    preemptingControlChanges.collect {
                        triggerChannel.trySend(Unit)
                    }
                }
                cancelWriterJob = launch {
                    while (!gate.isSealed()) {
                        triggerChannel.receiveCatching().getOrNull() ?: break
                        if (gate.isSealed()) break
                        if (!promptState.preemptionWon) {
                            val valid = try {
                                canPreempt()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                break
                            }
                            if (!valid || gate.isSealed()) continue
                            promptState.preemptionWon = true
                            val wonAt = monotonicTimeMs()
                            promptState.t0Ms = wonAt
                            budgetTimerJob = launch {
                                val elapsed = (monotonicTimeMs() - wonAt).coerceAtLeast(0L)
                                val remaining = (CancelTotalBudgetMs - elapsed).coerceAtLeast(0L)
                                if (remaining > 0L) delay(remaining)
                                var retiredActive: LiveAttachment? = null
                                var retiredProcess: Process? = null
                                val timerWon = gate.tryFailOrTimeout(AcpCancelBudgetExpiredInternal()) {
                                    if (attachment === active &&
                                        active.identity === expectedIdentity &&
                                        active.activePromptGate === gate
                                    ) {
                                        active.plannedRetirement = true
                                        retiredActive = attachment
                                        retiredProcess = process
                                        attachment = null
                                        process = null
                                        mutableSessionConfig.value = null
                                        if (activeUpdateHandler?.gate === gate) activeUpdateHandler = null
                                    }
                                }
                                if (timerWon) {
                                    cancelWriterJob?.cancel(AcpCancelBudgetExpiredInternal())
                                    retiredActive?.bridge?.closeWithCause(AcpCancelTimeoutException(externalSessionId))
                                    if (retiredActive == null) closeTransport(retiredProcess?.transport)
                                }
                            }
                        }
                        // Wait for full prompt line completion before sending any cancel frame.
                        promptSendCompletedSignal.await()
                        if (gate.isSealed()) break

                        val firstWinMs = checkNotNull(promptState.t0Ms)
                        val deltaMs = (firstWinMs - (promptState.tPromptMs ?: firstWinMs)).coerceAtLeast(0L)
                        val schedule = if (deltaMs < 100L) FastCancelBackoffMs else SteadyCancelBackoffMs
                        val minGapMs = schedule[1]
                        var lastWriteMs: Long? = null
                        var slotIndex = 0

                        while (slotIndex < schedule.size && !gate.isSealed()) {
                            val now = monotonicTimeMs()
                            val elapsedFromT0 = (now - firstWinMs).coerceAtLeast(0L)
                            if (elapsedFromT0 >= CancelTotalBudgetMs) break

                            if (slotIndex > 0) {
                                // Coalesce overdue slots without firing a burst, enforcing minGapMs.
                                while (slotIndex + 1 < schedule.size && elapsedFromT0 >= schedule[slotIndex + 1]) {
                                    slotIndex++
                                }
                                val slotTargetMs = firstWinMs + schedule[slotIndex]
                                val minGapTargetMs = (lastWriteMs ?: firstWinMs) + minGapMs
                                val waitMs = maxOf(slotTargetMs, minGapTargetMs) - monotonicTimeMs()
                                if (waitMs > 0L) {
                                    val budgetRemaining = (firstWinMs + CancelTotalBudgetMs) - monotonicTimeMs()
                                    if (budgetRemaining <= 0L) break
                                    delay(minOf(waitMs, budgetRemaining))
                                }
                            }
                            if (gate.isSealed()) break
                            if (monotonicTimeMs() - firstWinMs >= CancelTotalBudgetMs) break
                            if (attachment !== active || active.identity !== expectedIdentity || !isAttachmentCurrent(active)) break

                            val stillPreemptable = try {
                                canPreempt()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                break
                            }
                            if (!stillPreemptable || gate.isSealed()) break

                            // Before sending cancel_2, durably quarantine the session while keeping A open.
                            if (slotIndex >= 1 && !promptState.quarantinedBeforeResend) {
                                try {
                                    onQuarantineRequired()
                                    promptState.quarantinedBeforeResend = true
                                } catch (quarantineFailure: Throwable) {
                                    gate.tryFailOrTimeout(quarantineFailure) {
                                        if (attachment === active && active.identity === expectedIdentity) {
                                            active.plannedRetirement = true
                                            attachment = null
                                            process = null
                                            mutableSessionConfig.value = null
                                            if (activeUpdateHandler?.gate === gate) activeUpdateHandler = null
                                        }
                                    }
                                    active.bridge.closeWithCause(quarantineFailure)
                                    break
                                }
                                if (gate.isSealed()) break
                                if (attachment !== active || active.identity !== expectedIdentity || !isAttachmentCurrent(active)) break
                                val stillValidAfterQuarantine = try {
                                    canPreempt()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    break
                                }
                                if (!stillValidAfterQuarantine || gate.isSealed()) break
                            }

                            val remainingBudget = (firstWinMs + CancelTotalBudgetMs) - monotonicTimeMs()
                            if (remainingBudget <= 0L) break
                            val writeTimeoutMs = minOf(CancelWriteTimeoutMs, remainingBudget)

                            val enteredN = gate.tryEnterCancelWrite {
                                attachment === active &&
                                    active.identity === expectedIdentity &&
                                    active.bridge.isOpen
                            } ?: break

                            lastWriteMs = monotonicTimeMs()
                            var writeSucceeded = false
                            try {
                                withTimeout(writeTimeoutMs) {
                                    active.bridge.sendCancelLineRaw(externalSessionId)
                                }
                                writeSucceeded = true
                            } catch (failure: Throwable) {
                                gate.finishCancelWrite(succeeded = false)
                                if (failure !is AcpCancelBudgetExpiredInternal) {
                                    val writeErr = when (failure) {
                                        is TimeoutCancellationException -> AcpCancelWriteFailedException(
                                            externalSessionId,
                                            "ACP cancel #$enteredN write timed out after $writeTimeoutMs ms for session '$externalSessionId'.",
                                            failure,
                                        )
                                        is CancellationException -> failure
                                        else -> AcpCancelWriteFailedException(
                                            externalSessionId,
                                            "Could not send ACP cancel #$enteredN for session '$externalSessionId'.",
                                            failure,
                                        )
                                    }
                                    gate.tryFailOrTimeout(writeErr) {
                                        if (attachment === active && active.identity === expectedIdentity) {
                                            if (failure is TimeoutCancellationException) {
                                                active.plannedRetirement = true
                                            } else if (!active.plannedRetirement) {
                                                active.disconnectedUnexpectedly = true
                                            }
                                            attachment = null
                                            process = null
                                            mutableSessionConfig.value = null
                                            if (activeUpdateHandler?.gate === gate) activeUpdateHandler = null
                                        }
                                    }
                                    active.bridge.closeWithCause(writeErr)
                                }
                                break
                            } finally {
                                if (writeSucceeded) {
                                    gate.finishCancelWrite(succeeded = true)
                                    lastWriteMs = monotonicTimeMs()
                                }
                            }
                            slotIndex++
                        }
                        break
                    }
                }

                promptState.tPromptMs = monotonicTimeMs()
                try {
                    send()
                } catch (failure: Throwable) {
                    // Partial/unknown write unless AcpPromptNotAttemptedException proved zero bytes sent.
                    if (failure !is AcpPromptNotAttemptedException) {
                        active.bridge.closeWithCause(failure)
                        closeAttachmentLocked(
                            expectedIdentity = expectedIdentity,
                            expectedProcess = expectedProcess,
                            transportAlreadyClosed = true,
                        )
                    }
                    if (failure is CancellationException || failure is AcpPromptNotAttemptedException) throw failure
                    throw RecoverableTurnInterruptionException("Could not write ACP prompt.", failure)
                }
                promptSendCompletedSignal.complete(Unit)
                true
            }
            when (fencedOutcome) {
                AcpFencedPromptOutcome.NotSent -> AcpPromptOutcome.NotSent
                is AcpFencedPromptOutcome.Completed -> {
                    val dirtyCancelExit = fencedOutcome.dirtyCancelExit ||
                        promptState.quarantinedBeforeResend ||
                        fencedOutcome.cancelWritesEntered >= 2 ||
                        (fencedOutcome.cancelWritesEntered >= 1 && fencedOutcome.result.stopReason != "cancelled")
                    AcpPromptOutcome.Completed(
                        result = fencedOutcome.result,
                        preemptionWon = promptState.preemptionWon,
                        cancelWritesEntered = fencedOutcome.cancelWritesEntered,
                        dirtyCancelExit = dirtyCancelExit,
                        quarantinedBeforeResend = promptState.quarantinedBeforeResend,
                        disconnectedUnexpectedly = synchronized(attachmentStateLock) { active.disconnectedUnexpectedly },
                    )
                }
            }
        } catch (_: AcpCancelBudgetExpiredInternal) {
            AcpPromptOutcome.TimedOut(
                externalSessionId = externalSessionId,
                quarantined = promptState.quarantinedBeforeResend,
                disconnectedUnexpectedly = synchronized(attachmentStateLock) { active.disconnectedUnexpectedly },
            )
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                budgetTimerJob?.cancelAndJoin()
                observerJob?.cancelAndJoin()
                triggerChannel.close()
                cancelWriterJob?.cancelAndJoin()
                val gate = activeGate
                // Explicit Stop (A34): only if original lease still held, prompt send completed,
                // R is still undecided, and no prior cancel write was entered (n == 0).
                val shouldSendStopCancel = gate != null &&
                    !gate.isSealed() &&
                    gate.isPromptSendCompleted() &&
                    gate.cancelWritesEnteredSnapshot() == 0 &&
                    try {
                        canSendStopCancel()
                    } catch (_: Exception) {
                        false
                    }
                if (shouldSendStopCancel) {
                    val entered = gate.tryEnterCancelWrite {
                        attachment === active && active.identity === expectedIdentity && active.bridge.isOpen
                    }
                    if (entered != null) {
                        try {
                            withTimeoutOrNull(CancelWriteTimeoutMs) {
                                active.bridge.sendCancelLineRaw(externalSessionId)
                            }
                        } catch (failure: Exception) {
                            AcpHandleLogger.debug(failure) {
                                "Could not send ACP Stop cancel for $externalSessionId; closing bridge."
                            }
                        } finally {
                            gate.finishCancelWrite(succeeded = false)
                        }
                    }
                }
                if (attachment === active && active.identity === expectedIdentity && (gate == null || !gate.isSealed())) {
                    closeAttachmentLocked(
                        expectedIdentity = expectedIdentity,
                        expectedProcess = expectedProcess,
                    )
                }
            }
            throw cancelled
        } finally {
            withContext(NonCancellable) {
                budgetTimerJob?.cancelAndJoin()
                observerJob?.cancelAndJoin()
                triggerChannel.close()
                cancelWriterJob?.cancelAndJoin()
                activeGate?.let { gate ->
                    clearPromptUpdateHandler(gate)
                    synchronized(attachmentStateLock) {
                        if (active.activePromptGate === gate) active.activePromptGate = null
                    }
                }
            }
        }
    }

    /** Only the registry's prompt safe point may reconcile an already attached session. */
    internal suspend fun reconcileConfigOverrides(
        client: AcpClientConfig,
        cwd: AgentCwd,
        externalSessionId: String,
        overrides: Map<String, String>,
        beforeWrite: suspend () -> Unit,
    ): List<AcpConfigOption>? = mutex.withLock {
        val active = attachment ?: return@withLock null
        if (!isAttachmentCurrent(active)) {
            closeAttachmentLocked(planned = true)
            return@withLock null
        }
        if (active.client.id == client.id && active.client.launchKey() != client.launchKey()) {
            closeAttachmentLocked(planned = true)
            return@withLock null
        }
        if (active.client.id != client.id ||
            active.client.environmentId != cwd.environmentId ||
            active.cwd != cwd.path ||
            active.externalSessionId != externalSessionId
        ) {
            return@withLock null
        }
        reconcileConfigOverrides(active, overrides, beforeWrite)
    }

    private suspend fun reconcileConfigOverrides(
        active: LiveAttachment,
        overrides: Map<String, String>,
        beforeWrite: suspend () -> Unit,
    ): List<AcpConfigOption> {
        // Agy's mode is fixed when the attachment opens; it is not a user override.
        val isAgy = isAgyCommand(active.client.command)
        val desired = if (isAgy) overrides - "mode" else overrides
        fun requireCurrent() {
            if (!isAttachmentCurrent(active)) throw attachmentInterrupted(active.externalSessionId)
        }
        try {
            requireCurrent()
            var wroteOption = false
            for ((id, value) in desired) {
                if (active.bridge.knownConfigOptionValue(active.externalSessionId, id) == value) continue
                beforeWrite()
                currentCoroutineContext().ensureActive()
                requireCurrent()
                val writeOutcome = try {
                    // Hold the safe point until the bounded remote request settles.
                    withContext(NonCancellable) { active.bridge.setConfigOptionDetailed(active.externalSessionId, id, value) }
                } catch (timeout: TimeoutCancellationException) {
                    // The write has an unknown outcome; stop using this transport until reattachment.
                    active.bridge.closeWithCause(timeout)
                    throw RecoverableTurnInterruptionException("ACP config write timed out.", timeout)
                }
                requireCurrent()
                val freshObserved = writeOutcome.freshObservedValue
                if (freshObserved != null && freshObserved != value) {
                    throw IllegalStateException(
                        "ACP session did not restore persisted config option '$id': expected '$value', observed '$freshObserved'.",
                    )
                }
                wroteOption = true
            }
            return sessionConfig.value?.options.orEmpty().also {
                if (wroteOption) cacheOptions(active.client, it)
            }
        } catch (failure: Exception) {
            if (failure is CancellationException || failure is RecoverableTurnInterruptionException) throw failure
            if (!isAttachmentCurrent(active) || isDisconnectError(failure)) {
                throw attachmentInterrupted(active.externalSessionId, failure)
            }
            throw failure
        }
    }

    private suspend fun cacheOptions(client: AcpClientConfig, options: List<AcpConfigOption>) {
        if (options.isEmpty()) return
        try {
            configService.cacheClientConfigOptions(client, options)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AcpHandleLogger.debug(failure) { "Could not update the ACP client option catalog." }
        }
    }

    public suspend fun closeBridge() {
        mutex.withLock {
            closeAttachmentLocked()
        }
    }

    public suspend fun onEnvironmentDisconnected(environmentId: String, generation: Long) {
        val matching = matchingProcess(environmentId, generation) ?: return
        closeAttachmentLocked(
            expectedProcess = matching,
            interruption = AcpEnvironmentOfflineException(environmentId),
        )
    }

    internal fun matchesGeneration(environmentId: String, generation: Long): Boolean =
        matchingProcess(environmentId, generation) != null || expectedGeneration == generation

    private fun matchingProcess(environmentId: String, generation: Long): Process? = synchronized(attachmentStateLock) {
        val launched = process ?: return@synchronized null
        if (launched.environmentId != environmentId) return@synchronized null
        if (launched.generation == null) launched.disconnectedDuringOpen.add(generation)
        launched.takeIf { it.generation == generation }
    }

    internal fun hasLiveProcess(invocationId: String, environmentId: String, generation: Long): Boolean =
        synchronized(attachmentStateLock) {
            val launched = process ?: return@synchronized false
            !retired && launched.invocationId == invocationId && launched.environmentId == environmentId &&
                launched.generation == generation && (attachment?.bridge?.isOpen ?: launched.transport?.isOpen ?: true)
        }

    internal fun retire(interruption: RecoverableTurnInterruptionException) {
        closeAttachmentLocked(interruption = interruption, permanently = true)
    }

    override fun close(): Unit = retire(RecoverableTurnInterruptionException("ACP bridge has been retired."))

    private fun closeAttachmentLocked(
        expectedProcess: Process? = null,
        expectedIdentity: Any? = null,
        expectedGate: AcpV1Bridge.PromptRpcGate? = null,
        interruption: RecoverableTurnInterruptionException? = null,
        permanently: Boolean = false,
        planned: Boolean = false,
        transportAlreadyClosed: Boolean = false,
    ) {
        val (current, launched) = synchronized(attachmentStateLock) {
            if (expectedProcess != null && process !== expectedProcess) return
            if (expectedIdentity != null && attachment?.identity !== expectedIdentity) return
            if (expectedGate != null && attachment?.activePromptGate !== expectedGate) return
            if (permanently) retired = true
            val owned = attachment to process
            attachment?.let { active ->
                if (planned) {
                    active.plannedRetirement = true
                } else {
                    if (!active.plannedRetirement) active.disconnectedUnexpectedly = true
                    lastDisconnect = (active.bridge.transportFailure ?: interruption)?.let { active.externalSessionId to it }
                }
                if (activeUpdateHandler?.attachmentIdentity === active.identity) activeUpdateHandler = null
            }
            attachment = null
            process = null
            mutableSessionConfig.value = null
            owned
        }
        if (interruption != null) launched?.attachJob?.cancel(AttachRetired(interruption))
        if (current != null && !planned) {
            val disconnectFailure = interruption ?: attachmentInterrupted(
                current.externalSessionId,
                current.bridge.transportFailure,
            )
            current.activePromptGate?.tryFailOrTimeout(disconnectFailure)
        }
        if (!transportAlreadyClosed) {
            if (current != null) current.bridge.closeWithCause(interruption)
            else closeTransport(launched?.transport)
        }
    }

    private fun closeTransport(transport: AcpTransport?) {
        try {
            transport?.close()
        } catch (failure: Exception) {
            AcpHandleLogger.warn(failure) { "Could not close ACP transport ${transport?.bridgeId}." }
        }
    }

    private fun attachmentInterrupted(
        externalSessionId: String,
        cause: Throwable? = null,
    ): RecoverableTurnInterruptionException {
        val failure = cause ?: synchronized(attachmentStateLock) {
            attachment?.takeIf { it.externalSessionId == externalSessionId }?.bridge?.transportFailure
                ?: lastDisconnect?.takeIf { it.first == externalSessionId }?.second
        }
        return RecoverableTurnInterruptionException(
            "ACP bridge disconnected from session '$externalSessionId'." +
                (failure?.message?.takeIf(String::isNotBlank)?.let { " $it" } ?: ""),
            failure,
        )
    }

    private fun isAttachmentCurrent(current: LiveAttachment): Boolean {
        if (attachment !== current || !current.bridge.isOpen) return false
        val env = envProvider.resolveEnvironmentById(current.client.environmentId) ?: return false
        return env.online && (env.generation == null || env.generation == current.generation)
    }

    private fun isRecoverableConnectionFailure(
        environmentId: String,
        failure: Throwable,
        transportOpen: Boolean,
    ): Boolean {
        if (!transportOpen) return true
        if (envProvider.resolveEnvironmentById(environmentId)?.online != true) return true
        return isDisconnectError(failure)
    }

    public companion object {
        internal fun isExternalMissingError(failure: AcpRpcException): Boolean {
            if (failure.code == MethodNotFound) {
                return failure.suppressed.filterIsInstance<AcpRpcException>().any {
                    it.code != MethodNotFound && isExternalMissingError(it)
                }
            }
            val message = failure.rpcMessage
            return message.contains("not found", ignoreCase = true) ||
                message.contains("unknown session", ignoreCase = true) ||
                message.contains("no such session", ignoreCase = true)
        }

        internal fun isDisconnectError(failure: Throwable): Boolean {
            if (failure is AcpCancelTimeoutException) return false
            if (failure is AcpTransportClosedException || failure is AcpPromptNotAttemptedException) return true
            val message = failure.message ?: return false
            return message.contains("ACP transport closed", ignoreCase = true) ||
                message.contains("environment is no longer available", ignoreCase = true) ||
                message.contains("is offline", ignoreCase = true) ||
                message.contains("Environment disconnected", ignoreCase = true) ||
                message.contains("bridge disconnected", ignoreCase = true)
        }
    }
}
