package io.github.stream29.kodex.provider.llm.acp

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpBridgeDirectory
import io.github.stream29.kodex.acp.backend.AcpConfigProjection
import io.github.stream29.kodex.acp.backend.AcpProjectionWrite
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpEnvironmentOfflineException
import io.github.stream29.kodex.acp.backend.AcpLaunchKey
import io.github.stream29.kodex.acp.backend.RemoteAcpTransport
import io.github.stream29.kodex.acp.backend.filterVisibleAcpConfigOptions
import io.github.stream29.kodex.acp.backend.isAgyCommand
import io.github.stream29.kodex.acp.backend.launchKey
import io.github.stream29.kodex.acp.backend.projectionHash
import io.github.stream29.kodex.acp.backend.requireOnlineEnvironment
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentruntime.contract.LiveAcpAttachment
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import java.util.UUID
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

private val AcpHandleLogger = KotlinLogging.logger {}
private const val CancelWriteTimeoutMs = 3_000L
private const val CancelTotalBudgetMs = 8_000L
private const val NonAgyStageTimeoutMs = 30_000L
private const val LiveConfigWriteTimeoutMs = 30_000L
internal const val PromptWriteTimeoutMs = 30_000L
private const val BestEffortCacheOptionsMaxTimeoutMs = 2_000L
private val FastCancelBackoffMs = longArrayOf(0L, 100L, 600L, 1_800L)
private val SteadyCancelBackoffMs = longArrayOf(0L, 1_200L, 3_500L)

/**
 * Thrown when an online ACP prompt exceeds the cooperative cancellation response budget (8 s)
 * after durable quarantine and bridge retirement, and no ordinary control remains to drain.
 *
 * Deliberately NOT a [RecoverableTurnInterruptionException] and NOT matched by
 * [AcpBridgeHandle.isDisconnectError], so the turn runner settles a durable `Completed.Failure`
 * without triggering offline Watchdog recovery or launching a phantom follow-up prompt.
 */
internal class AcpCancelTimeoutException(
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

internal class StageTimedOutInternal(val stage: String) : IllegalStateException("ACP cold attach stage '$stage' timed out.")

internal suspend fun <T> withAttachStageBudget(stage: String, attemptTimeout: Duration?, block: suspend () -> T): T =
    if (attemptTimeout == null) {
        withTimeoutOrNull(NonAgyStageTimeoutMs) { block() } ?: throw StageTimedOutInternal(stage)
    } else {
        block()
    }

internal suspend fun <T : Any> withLiveConfigBudget(write: suspend () -> T, retire: () -> Unit): T? =
    withTimeoutOrNull(LiveConfigWriteTimeoutMs) { write() } ?: run {
        retire()
        null
    }

internal class AcpAttachPreemptedCancellation : CancellationException("ACP cold attach preempted by valid control.")

internal fun Throwable.isAcpAttachPreemptedCancellation(): Boolean {
    var cursor: Throwable? = this
    var depth = 0
    while (cursor != null && depth < 16) {
        if (cursor is AcpAttachPreemptedCancellation) return true
        cursor = cursor.cause
        depth++
    }
    return false
}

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
internal class AcpClientUnavailableException(
    public val clientConfigId: String,
    message: String = "ACP client profile '$clientConfigId' was not found. Switch to an available ACP client or Responses provider.",
) : IllegalStateException(message)

/** Last reported option inventory for one external session, not the shared ACP client catalog. */
internal data class AcpSessionConfigSnapshot(
    public val clientConfigId: String,
    public val cwd: String,
    public val externalSessionId: String,
    public val options: List<AcpConfigOption>,
    val attachmentGeneration: Long,
    val configRev: Long,
) {
    /** Compare with a durable cursor already resolved for the current execution settings. */
    public fun matchesContinuation(cursor: Continuation.Acp?): Boolean =
        cursor != null && clientConfigId == cursor.clientConfigId && cwd == cursor.cwd.path &&
            externalSessionId == cursor.externalSessionId
}

/** Outcome of attaching or opening an ACP external session on [AcpBridgeHandle]. */
internal sealed interface AcpAttachResult {
    public val externalSessionId: String
    public val configOptions: List<AcpConfigOption>

    public data class Reused(
        override val externalSessionId: String,
        override val configOptions: List<AcpConfigOption>,
        public val systemPromptDelivery: AcpSystemPromptDelivery = AcpSystemPromptDelivery.Disabled,
    ) : AcpAttachResult

    public data class Resumed(
        override val externalSessionId: String,
        override val configOptions: List<AcpConfigOption>,
        public val systemPromptDelivery: AcpSystemPromptDelivery = AcpSystemPromptDelivery.Disabled,
    ) : AcpAttachResult

    public data class Created(
        override val externalSessionId: String,
        override val configOptions: List<AcpConfigOption>,
        public val systemPromptDelivery: AcpSystemPromptDelivery,
    ) : AcpAttachResult {
        public val systemPromptAppendApplied: Boolean
            get() = systemPromptDelivery == AcpSystemPromptDelivery.Applied
    }

    public data class ExternalMissing(
        override val externalSessionId: String,
        public val cause: AcpRpcException,
    ) : AcpAttachResult {
        override val configOptions: List<AcpConfigOption> = emptyList()
    }
}

internal val DefaultAttachmentGenerationSequence: () -> Long = java.util.concurrent.atomic.AtomicLong()::incrementAndGet


/** A single reusable ACP binding; the registry owns its lifetime independently of Agent residency. */
internal class AcpBridgeHandle(
    private val scope: CoroutineScope,
    private val agentId: AgentId,
    private val configService: AcpClientConfigService,
    private val envProvider: AcpEnvironmentBridgeProvider,
    private val activeOwner: suspend (AgentId) -> UserContext?,
    private val injectKodexSystemPrompt: Boolean = true,
    private val expectedGeneration: Long? = null,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val nextAttachmentGeneration: () -> Long = DefaultAttachmentGenerationSequence,
) : AutoCloseable {
    private val mutex = Mutex()
    // The RPC reader must not wait for the operation mutex: it delivers the responses its owner awaits.
    private val attachmentStateLock = Any()

    // Kept independently of the attached external session: a launched process can call the
    // backend while initialize/session-resume is still in flight.
    private class Process(
        val environmentId: String,
        var generation: Long?,
        val invocationId: String,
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
    internal fun processId(): String? = synchronized(attachmentStateLock) { process?.transport?.bridgeId }
    private var retired = false
    private var retiredInterruption: RecoverableTurnInterruptionException? = null

    private class LiveAttachment(
        val invocationId: String,
        val attachmentGeneration: Long,
        val client: AcpClientConfig,
        val generation: Long,
        val cwd: String,
        val externalSessionId: String,
        val bridge: AcpV1Bridge,
        val identity: Any,
        val systemPromptAppend: String?,
        val delivery: AcpSystemPromptDelivery,
        var pendingFallbackParts: List<AcpPromptPart.Text>,
    ) {
        var plannedRetirement: Boolean = false
        var configRev: Long = 0
        var disconnectedUnexpectedly: Boolean = false
        var activePromptGate: AcpV1Bridge.PromptRpcGate? = null
    }

    private class ActiveUpdateHandler(
        val attachmentIdentity: Any,
        val gate: AcpV1Bridge.PromptRpcGate,
        val handler: suspend (AcpV1SessionUpdate) -> Unit,
    )

    @Volatile
    private var attachment: LiveAttachment? = null

    private var lastDisconnect: Pair<String, Throwable>? = null

    private var activeUpdateHandler: ActiveUpdateHandler? = null

    private val mutableSessionConfig = MutableStateFlow<AcpSessionConfigSnapshot?>(null)
    public val sessionConfig: StateFlow<AcpSessionConfigSnapshot?> = mutableSessionConfig.asStateFlow()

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

    internal fun currentAttachmentIdentity(): Any? =
        synchronized(attachmentStateLock) { attachment?.identity }

    internal fun currentAttachmentIdentity(externalSessionId: String): Any? =
        synchronized(attachmentStateLock) {
            attachment?.takeIf { it.externalSessionId == externalSessionId && isAttachmentCurrent(it) }?.identity
        }

    internal fun closeAttachmentIfMatches(
        expectedIdentity: Any?,
        planned: Boolean,
        urgent: Boolean = false,
    ) {
        if (expectedIdentity == null) return
        closeAttachmentLocked(
            expectedIdentity = expectedIdentity,
            planned = planned,
            urgent = urgent,
        )
    }

    internal fun pendingPromptPrefix(expectedIdentity: Any?): List<AcpPromptPart.Text> =
        synchronized(attachmentStateLock) {
            attachment?.takeIf { it.identity === expectedIdentity }?.pendingFallbackParts.orEmpty()
        }

    internal fun markPromptPrefixSent(expectedIdentity: Any?, sentParts: List<AcpPromptPart.Text>) {
        if (sentParts.isEmpty()) return
        synchronized(attachmentStateLock) {
            val active = attachment?.takeIf { it.identity === expectedIdentity } ?: return
            if (active.pendingFallbackParts === sentParts) {
                active.pendingFallbackParts = emptyList()
            }
        }
    }

    private fun publishConfig(active: LiveAttachment, options: List<AcpConfigOption>): AcpSessionConfigSnapshot {
        return AcpSessionConfigSnapshot(
            active.client.id, active.cwd, active.externalSessionId,
            filterVisibleAcpConfigOptions(options, isAgyCommand(active.client.command)).map { it.copy(options = it.options.toList()) },
            active.attachmentGeneration, Math.incrementExact(active.configRev).also { active.configRev = it },
        ).also { mutableSessionConfig.value = it }
    }

    private suspend fun deliverProjection(
        directory: AcpBridgeDirectory, active: LiveAttachment, bridgeId: String, initial: AcpSessionConfigSnapshot,
    ) {
        val live = LiveAcpAttachment(agentId, active.invocationId, active.client.environmentId, active.generation, active.attachmentGeneration)
        val hash = active.client.launchKey().projectionHash()
        fun write(snapshot: AcpSessionConfigSnapshot, expected: Long?) = AcpProjectionWrite(
            bridgeId, live, expected, snapshot.configRev,
            AcpConfigProjection(hash, snapshot.clientConfigId, snapshot.cwd, snapshot.externalSessionId, snapshot.options),
        )
        if (!directory.publishAttachment(write(initial, null))) throw AcpEnvironmentOfflineException(active.client.environmentId)
        // StateFlow conflates intermediate updates, including callbacks racing the initial CAS.
        scope.launch {
            var published = initial.configRev
            sessionConfig.takeWhile { it?.attachmentGeneration == live.attachmentGeneration }.collect {
                while (isActive && attachment === active) {
                    val latest = sessionConfig.value ?: run {
                        coroutineContext[Job]?.cancel()
                        return@collect
                    }
                    if (latest.attachmentGeneration != live.attachmentGeneration) {
                        coroutineContext[Job]?.cancel()
                        return@collect
                    }
                    if (latest.configRev <= published) break
                    try {
                        if (!directory.publishAttachment(write(latest, live.attachmentGeneration))) {
                            coroutineContext[Job]?.cancel()
                            return@collect
                        }
                        published = latest.configRev
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        delay(500L)
                    }
                }
            }
        }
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

    internal fun requireExpectedGeneration(clientConfig: AcpClientConfig) {
        val retiredNow = synchronized(attachmentStateLock) {
            if (retired) retiredInterruption ?: RecoverableTurnInterruptionException("ACP bridge has been retired.")
            else null
        }
        if (retiredNow != null) throw copyRetiredInterruption(retiredNow)
        val env = envProvider.requireOnlineEnvironment(clientConfig.environmentId)
        if (expectedGeneration != null && env.generation != expectedGeneration) {
            throw AcpEnvironmentOfflineException(clientConfig.environmentId, "The ACP environment connection changed.")
        }
    }

    private fun copyRetiredInterruption(
        source: RecoverableTurnInterruptionException?,
        cause: Throwable? = null,
    ): RecoverableTurnInterruptionException = when (source) {
        is AcpEnvironmentOfflineException -> AcpEnvironmentOfflineException(
            environmentId = source.environmentId,
            message = source.message ?: "Environment '${source.environmentId}' is offline.",
            cause = cause ?: source.cause,
        )
        else -> RecoverableTurnInterruptionException(
            source?.message ?: "ACP bridge has been retired.",
            cause ?: source?.cause,
        )
    }

    private sealed interface ColdAttachWorkResult {
        data class Ready(
            val generation: Long,
            val identity: Any,
            val bridge: AcpV1Bridge,
            val opened: AcpV1SessionOpenResult,
        ) : ColdAttachWorkResult

        data class ExternalMissing(
            val externalSessionId: String,
            val cause: AcpRpcException,
        ) : ColdAttachWorkResult
    }

    internal data class PlannedConfigOption(
        val id: String,
        val value: String,
        val source: AcpConfigOptionSource,
    ) {
        fun required(isAgy: Boolean): Boolean = when (source) {
            AcpConfigOptionSource.PersistedOverride, AcpConfigOptionSource.FrozenDefault -> true
            AcpConfigOptionSource.RuntimeDefault -> isAgy && id == "model"
            AcpConfigOptionSource.AgyFixedMode -> false
        }

        fun unavailable(isAgy: Boolean, choices: List<String>): Boolean =
            ((isAgy && id == "model") || choices.isNotEmpty()) && value !in choices
    }

    internal suspend fun ensureAttached(
        clientConfig: AcpClientConfig,
        cwd: String,
        expectedExternalSessionId: String?,
        configOverrides: Map<String, String>,
        frozenDefaultModel: String? = null,
        newSessionHistoryPrompt: String? = null,
        systemPromptAppend: String? = null,
        coldAttachTimeout: Duration? = null,
        activityDeadline: ComparableTimeMark? = null,
    ): AcpAttachResult = try {
        mutex.withLock {
            coroutineScope {
                attach(
                    clientConfig = clientConfig,
                    cwd = cwd,
                    expectedExternalSessionId = expectedExternalSessionId,
                    configOverrides = configOverrides,
                    frozenDefaultModel = frozenDefaultModel,
                    newSessionHistoryPrompt = newSessionHistoryPrompt,
                    systemPromptAppend = if (injectKodexSystemPrompt) systemPromptAppend else null,
                    coldAttachTimeout = coldAttachTimeout,
                    activityDeadline = activityDeadline,
                )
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
        frozenDefaultModel: String?,
        newSessionHistoryPrompt: String?,
        systemPromptAppend: String?,
        coldAttachTimeout: Duration?,
        activityDeadline: ComparableTimeMark?,
    ): AcpAttachResult {
        val env = envProvider.requireOnlineEnvironment(clientConfig.environmentId)
        if (expectedGeneration != null && env.generation != expectedGeneration) {
            throw AcpEnvironmentOfflineException(clientConfig.environmentId, "The ACP environment connection changed.")
        }
        val isAgy = isAgyCommand(clientConfig.command)
        val operation = if (expectedExternalSessionId == null) "newSession" else "resumeSession"
        val current = attachment
        val reusableCurrent = current?.takeIf {
            isAttachmentCurrent(it) &&
                it.client.id == clientConfig.id &&
                it.client.launchKey() == clientConfig.launchKey() &&
                it.cwd == cwd &&
                expectedExternalSessionId != null &&
                it.externalSessionId == expectedExternalSessionId &&
                it.systemPromptAppend == systemPromptAppend &&
                (!isAgy || !listModels(it.bridge.observedConfigOptions(it.externalSessionId)).isEmptyCatalog)
        }
        if (reusableCurrent != null) {
            // Reused fast path runs outside cold-attach timeout so existing live NonCancellable
            // config writes are never truncated by the cold-attach budget.
            val options = reconcileConfigOverrides(
                active = reusableCurrent,
                overrides = configOverrides,
                frozenDefaultModel = frozenDefaultModel,
                requireActiveModelAtEnd = true,
                operation = "reusedSession",
                beforeWrite = {},
            )
            return AcpAttachResult.Reused(reusableCurrent.externalSessionId, options, reusableCurrent.delivery)
        }

        // In-place bridge replacement (including AGY Reused empty catalog, launchKey/cwd change):
        // skip the 10 s LocalClose drain barrier so cold attach can acquire ownership promptly.
        closeAttachmentLocked(planned = true, urgent = true)

        if (coldAttachTimeout != null && coldAttachTimeout <= Duration.ZERO) {
            currentCoroutineContext().ensureActive()
            val retiredNow = synchronized(attachmentStateLock) {
                if (retired) retiredInterruption ?: RecoverableTurnInterruptionException("ACP bridge has been retired.")
                else null
            }
            if (retiredNow != null) {
                throw copyRetiredInterruption(retiredNow)
            }
            val envNow = envProvider.resolveEnvironmentById(clientConfig.environmentId)
            if (envNow?.online != true || (expectedGeneration != null && envNow.generation != expectedGeneration)) {
                throw AcpEnvironmentOfflineException(clientConfig.environmentId, "The ACP environment connection changed.")
            }
            throw buildAttachFailure(
                operation = operation,
                stage = "before_open",
                client = clientConfig,
                detail = "timed out before opening ACP bridge (no remaining budget)",
                retryable = false,
            )
        }

        val attempt = Process(
            environmentId = clientConfig.environmentId,
            generation = env.generation,
            invocationId = UUID.randomUUID().toString(),
            attachJob = currentCoroutineContext()[Job],
        )
        synchronized(attachmentStateLock) {
            if (retired) {
                throw copyRetiredInterruption(retiredInterruption)
            }
            process = attempt
        }

        var stage = "open_transport"
        var openedTransport: AcpTransport? = null
        var openedBridge: AcpV1Bridge? = null
        var delivered = false
        var cleanupCause: Throwable? = null

        suspend fun <T> stageCall(stageName: String, block: suspend () -> T): T {
            stage = stageName
            return withAttachStageBudget(stageName, coldAttachTimeout, block)
        }

        suspend fun translateColdAttachTimeout(timeoutStage: String, cause: TimeoutCancellationException?): Nothing {
            currentCoroutineContext().ensureActive()
            val retiredNow = synchronized(attachmentStateLock) {
                if (retired) retiredInterruption ?: RecoverableTurnInterruptionException("ACP bridge has been retired.")
                else null
            }
            if (retiredNow != null) {
                throw copyRetiredInterruption(retiredNow, cause)
            }
            val envNow = envProvider.resolveEnvironmentById(clientConfig.environmentId)
            val expectedEnvGen = attempt.generation ?: env.generation
            val sameGen = envNow?.online == true &&
                (expectedGeneration == null || envNow.generation == expectedGeneration) &&
                (expectedEnvGen == null || envNow.generation == null || envNow.generation == expectedEnvGen)
            val disconnectedGen = synchronized(attachmentStateLock) {
                (expectedEnvGen != null && expectedEnvGen in attempt.disconnectedDuringOpen) ||
                    (envNow?.generation != null && envNow.generation in attempt.disconnectedDuringOpen)
            }
            // Do NOT inspect !transport.isOpen / !bridge.isOpen / process == null here:
            // RemoteAcpTransport.sendLine self-closes on TimeoutCancellationException.
            if (!sameGen || disconnectedGen) {
                throw AcpEnvironmentOfflineException(
                    environmentId = clientConfig.environmentId,
                    message = "ACP bridge disconnected while attaching session.",
                    cause = openedBridge?.transportFailure ?: cause,
                )
            }
            val detail = if (coldAttachTimeout != null) {
                "timed out waiting for stage '$timeoutStage' (attempt timeout=${coldAttachTimeout.inWholeMilliseconds} ms)"
            } else {
                "timed out waiting for stage '$timeoutStage' after $NonAgyStageTimeoutMs ms"
            }
            val timeoutFailure = buildAttachFailure(
                operation = operation,
                stage = timeoutStage,
                client = clientConfig,
                detail = detail,
                retryable = isAgy && coldAttachTimeout != null,
                cause = cause,
            )
            cleanupCause = timeoutFailure
            throw timeoutFailure
        }

        suspend fun executeColdAttachWork(): ColdAttachWorkResult {
            // Never mutate this.attachment, never call publishConfig, and never set delivered = true
            // inside the timed cold-attach work block.
            val (generation, transport) = try {
                stageCall("open_transport") {
                    val owner = activeOwner(agentId) ?: throw AcpClientUnavailableException(clientConfig.id)
                    val bound = configService.bindClientConfig(owner, clientConfig.id)
                    if (bound?.launchKey() != clientConfig.launchKey()) throw AcpClientUnavailableException(clientConfig.id)
                    envProvider.openTransport(
                        clientConfig.environmentId, clientConfig.command, clientConfig.args, agentId, attempt.invocationId,
                    )
                }
            } catch (invalid: IllegalArgumentException) {
                throw buildAttachFailure(
                    operation = operation,
                    stage = "open_transport",
                    client = clientConfig,
                    detail = invalid.message ?: "invalid ACP transport launch configuration",
                    retryable = false,
                    cause = invalid,
                )
            }
            openedTransport = transport
            val accepted = synchronized(attachmentStateLock) {
                if (retired || process !== attempt || generation in attempt.disconnectedDuringOpen ||
                    (attempt.generation != null && attempt.generation != generation)
                ) false else {
                    attempt.generation = generation
                    attempt.transport = transport
                    true
                }
            }
            if (!accepted) {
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
                            registered.attachmentIdentity === identity && registered.gate.acceptsUpdates()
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
            openedBridge = bridge
            // The reader must publish the transport cause before attachment cleanup runs.
            bridge.onReaderEnd { closeAttachmentLocked(expectedProcess = attempt, transportAlreadyClosed = true) }

            // Run initialize strictly outside both narrow session/new and session/resume catches
            // so initialize RPC errors (even containing "not found") are never misclassified as
            // ExternalMissing or session/new retries.
            try {
                stageCall("initialize") { bridge.ensureInitialized() }
            } catch (failure: AcpRpcException) {
                throw buildAttachFailure(
                    operation = operation,
                    stage = "initialize",
                    client = clientConfig,
                    detail = "initialize RPC rejected",
                    retryable = false,
                    rpcCause = failure,
                )
            }

            val opened = if (expectedExternalSessionId == null) {
                // When injectKodexSystemPrompt == false (Disabled), append MUST be strictly null;
                // newSessionHistoryPrompt is delivered via pendingFallbackParts on the first prompt.
                val append = systemPromptAppend?.let {
                    listOfNotNull(it, newSessionHistoryPrompt).joinToString("\n\n")
                }
                try {
                    stageCall("session_new") { bridge.newSession(cwd, append) }
                } catch (failure: AcpRpcException) {
                    throw buildAttachFailure(
                        operation = operation,
                        stage = "session_new",
                        client = clientConfig,
                        detail = "session/new RPC rejected",
                        retryable = isRetryableAgySessionNewInternalError(clientConfig, failure),
                        rpcCause = failure,
                    )
                } catch (failure: AcpAttachFailure) {
                    throw buildAttachFailure(
                        operation = operation,
                        stage = failure.stage,
                        client = clientConfig,
                        detail = failure.message ?: "session/new rejected",
                        retryable = failure.retryable,
                        cause = failure.cause ?: failure,
                    )
                }
            } else {
                try {
                    stageCall("session_resume") {
                        bridge.resumeSession(expectedExternalSessionId, cwd, systemPromptAppend)
                    }
                } catch (failure: AcpRpcException) {
                    if (isExternalMissingError(failure)) {
                        return ColdAttachWorkResult.ExternalMissing(expectedExternalSessionId, failure)
                    }
                    throw buildAttachFailure(
                        operation = operation,
                        stage = "session_resume",
                        client = clientConfig,
                        detail = "session/resume RPC rejected",
                        retryable = false,
                        rpcCause = failure,
                    )
                } catch (failure: AcpAttachFailure) {
                    throw buildAttachFailure(
                        operation = operation,
                        stage = failure.stage,
                        client = clientConfig,
                        detail = failure.message ?: "session/resume rejected",
                        retryable = failure.retryable,
                        cause = failure.cause ?: failure,
                    )
                }
            }
            if (isAgy) {
                stage = AcpAttachStageEmptyCatalog
                val openCatalog = listModels(bridge.observedConfigOptions(opened.externalSessionId))
                if (openCatalog.isEmptyCatalog) {
                    throw buildEmptyModelCatalogFailure(
                        operation = operation,
                        client = clientConfig,
                        externalSessionId = opened.externalSessionId,
                        catalog = openCatalog,
                        retryable = true,
                    )
                }
            }
            val planned = buildConfigPlan(
                clientConfig = clientConfig,
                configOverrides = configOverrides,
                frozenDefaultModel = frozenDefaultModel,
                includeDefaults = expectedExternalSessionId == null,
                includeAgyFixedMode = isAgy,
                isAgy = isAgy,
            )
            applyConfigPlan(
                client = clientConfig,
                bridge = bridge,
                externalSessionId = opened.externalSessionId,
                operation = operation,
                entries = planned,
                isAgy = isAgy,
                requireActiveModelAtEnd = false,
                liveAttachment = null,
                onStage = { stage = it },
                beforeWrite = {},
                afterWriteCheck = {},
                runColdWrite = { writeStage, write -> stageCall(writeStage, write) },
            )
            return ColdAttachWorkResult.Ready(generation, identity, bridge, opened)
        }

        try {
            val workResult = try {
                if (coldAttachTimeout != null) {
                    withTimeoutOrNull(coldAttachTimeout) { executeColdAttachWork() }
                        ?: translateColdAttachTimeout(stage, cause = null)
                } else {
                    executeColdAttachWork()
                }
            } catch (stageTimeout: StageTimedOutInternal) {
                translateColdAttachTimeout(stageTimeout.stage, cause = null)
            } catch (timeout: TimeoutCancellationException) {
                translateColdAttachTimeout(stage, cause = timeout)
            } catch (cancelled: CancellationException) {
                cleanupCause = cancelled
                throw cancelled
            } catch (failure: Throwable) {
                cleanupCause = failure
                // Stop/parent cancel, handle retirement, or environment offline/generation change
                // take precedence over online rejections while preserving the original rejection as cause.
                currentCoroutineContext().ensureActive()
                val retiredNow = synchronized(attachmentStateLock) {
                    if (retired) retiredInterruption ?: RecoverableTurnInterruptionException("ACP bridge has been retired.")
                    else null
                }
                if (retiredNow != null) {
                    throw copyRetiredInterruption(retiredNow, failure)
                }
                val envNow = envProvider.resolveEnvironmentById(clientConfig.environmentId)
                val expectedEnvGen = attempt.generation ?: env.generation
                val sameGen = envNow?.online == true &&
                    (expectedGeneration == null || envNow.generation == expectedGeneration) &&
                    (expectedEnvGen == null || envNow.generation == null || envNow.generation == expectedEnvGen)
                val disconnectedGen = synchronized(attachmentStateLock) {
                    (expectedEnvGen != null && expectedEnvGen in attempt.disconnectedDuringOpen) ||
                        (envNow?.generation != null && envNow.generation in attempt.disconnectedDuringOpen)
                }
                if (!sameGen || disconnectedGen) {
                    throw AcpEnvironmentOfflineException(
                        environmentId = clientConfig.environmentId,
                        message = failure.message ?: "ACP bridge disconnected while attaching session.",
                        cause = failure,
                    )
                }
                confirmedOnlineFailure(failure) { openedBridge?.transportFailure }?.let { throw it }
                val processStillCurrent = synchronized(attachmentStateLock) { process === attempt }
                val transportOpen = openedBridge?.isOpen ?: (openedTransport?.isOpen ?: false)
                if (!processStillCurrent ||
                    (failure !is RecoverableTurnInterruptionException &&
                        isRecoverableConnectionFailure(clientConfig.environmentId, failure, transportOpen = transportOpen))
                ) {
                    throw AcpEnvironmentOfflineException(
                        environmentId = clientConfig.environmentId,
                        message = failure.message ?: "ACP bridge disconnected while attaching session.",
                        cause = failure,
                    )
                }
                throw failure
            }

            val ready = when (workResult) {
                is ColdAttachWorkResult.ExternalMissing -> {
                    cleanupCause = workResult.cause
                    return AcpAttachResult.ExternalMissing(workResult.externalSessionId, workResult.cause)
                }
                is ColdAttachWorkResult.Ready -> workResult
            }
            currentCoroutineContext().ensureActive()
            if (isAgy) {
                val (expectedModelTarget, expectedModelSource) = resolveExpectedAcpModel(
                    configOverrides = configOverrides,
                    frozenDefaultModel = frozenDefaultModel,
                    clientDefaults = clientConfig.defaults,
                    allowRuntimeDefault = expectedExternalSessionId == null,
                )
                try {
                    requireAgyActiveModelReady(
                        client = clientConfig,
                        externalSessionId = ready.opened.externalSessionId,
                        observedOptions = ready.bridge.observedConfigOptions(ready.opened.externalSessionId),
                        expectedModelTarget = expectedModelTarget,
                        expectedModelSource = expectedModelSource,
                        operation = operation,
                    )
                } catch (rejected: AcpAttachFailure) {
                    cleanupCause = rejected
                    currentCoroutineContext().ensureActive()
                    val retiredNow = synchronized(attachmentStateLock) {
                        if (retired) retiredInterruption ?: RecoverableTurnInterruptionException("ACP bridge has been retired.")
                        else null
                    }
                    if (retiredNow != null) throw copyRetiredInterruption(retiredNow, rejected)
                    val envNow = envProvider.resolveEnvironmentById(clientConfig.environmentId)
                    val expectedEnvGen = attempt.generation ?: env.generation
                    val sameGen = envNow?.online == true &&
                        (expectedGeneration == null || envNow.generation == expectedGeneration) &&
                        (expectedEnvGen == null || envNow.generation == null || envNow.generation == expectedEnvGen)
                    val disconnectedGen = synchronized(attachmentStateLock) {
                        (expectedEnvGen != null && expectedEnvGen in attempt.disconnectedDuringOpen) ||
                            (envNow?.generation != null && envNow.generation in attempt.disconnectedDuringOpen)
                    }
                    if (!sameGen || disconnectedGen) {
                        throw AcpEnvironmentOfflineException(
                            environmentId = clientConfig.environmentId,
                            message = rejected.message ?: "ACP bridge disconnected while attaching session.",
                            cause = rejected,
                        )
                    }
                    ready.bridge.transportFailure?.let { eof -> rejected.addSuppressedIfSafe(eof) }
                    throw rejected
                }
            }

            // Best-effort bounded catalog cache write BEFORE pre-delivery fence so disconnect or
            // generation change during cache suspension is caught before attachment publication.
            val observedBeforeDelivery = filterVisibleAcpConfigOptions(
                ready.bridge.observedConfigOptions(ready.opened.externalSessionId).orEmpty(),
                isAgy,
            )
            if (observedBeforeDelivery.isNotEmpty() &&
                (!isAgy || !listModels(observedBeforeDelivery).isEmptyCatalog)
            ) {
                val cacheCap = if (activityDeadline != null) {
                    val remaining = -activityDeadline.elapsedNow()
                    if (remaining <= Duration.ZERO) null
                    else minOf(remaining, BestEffortCacheOptionsMaxTimeoutMs.milliseconds)
                } else {
                    BestEffortCacheOptionsMaxTimeoutMs.milliseconds
                }
                if (cacheCap == null) {
                    AcpHandleLogger.warn {
                        "Skipping ACP option catalog cache write for client '${clientConfig.id}': remaining cold-attach budget exhausted."
                    }
                } else {
                    val cached = withTimeoutOrNull(cacheCap) {
                        cacheOptions(clientConfig, observedBeforeDelivery)
                        true
                    }
                    if (cached == null) {
                        AcpHandleLogger.warn {
                            "Timed out updating ACP option catalog for client '${clientConfig.id}' after ${cacheCap.inWholeMilliseconds} ms; continuing session delivery."
                        }
                    }
                }
            }

            // Atomic delivery strictly outside withTimeoutOrNull after re-checking online/generation/retired/attempt.
            currentCoroutineContext().ensureActive()
            val envAtDelivery = envProvider.resolveEnvironmentById(clientConfig.environmentId)
            if (envAtDelivery?.online != true ||
                (expectedGeneration != null && envAtDelivery.generation != expectedGeneration) ||
                (envAtDelivery.generation != null && envAtDelivery.generation != ready.generation)
            ) {
                throw AcpEnvironmentOfflineException(clientConfig.environmentId, "The ACP environment connection changed.")
            }
            if (!ready.bridge.isOpen) {
                throw AcpEnvironmentOfflineException(
                    clientConfig.environmentId, "ACP bridge disconnected while attaching.", ready.bridge.transportFailure,
                )
            }
            val coldHistory = newSessionHistoryPrompt.takeIf { expectedExternalSessionId == null }
            val initialPendingFallbackParts = when (ready.opened.systemPromptDelivery) {
                AcpSystemPromptDelivery.Applied -> emptyList()
                AcpSystemPromptDelivery.Disabled -> listOfNotNull(coldHistory)
                AcpSystemPromptDelivery.FallbackRequired -> listOfNotNull(systemPromptAppend, coldHistory)
            }
            val active = LiveAttachment(
                invocationId = attempt.invocationId,
                attachmentGeneration = nextAttachmentGeneration().also { require(it > 0L) },
                client = clientConfig,
                generation = ready.generation,
                cwd = cwd,
                externalSessionId = ready.opened.externalSessionId,
                bridge = ready.bridge,
                identity = ready.identity,
                systemPromptAppend = systemPromptAppend,
                delivery = ready.opened.systemPromptDelivery,
                pendingFallbackParts = initialPendingFallbackParts.map { AcpPromptPart.Text(it) },
            )
            val initial = synchronized(attachmentStateLock) {
                if (retired) {
                    throw copyRetiredInterruption(retiredInterruption)
                }
                if (process !== attempt || ready.generation in attempt.disconnectedDuringOpen) {
                    throw AcpEnvironmentOfflineException(
                        clientConfig.environmentId, "ACP bridge disconnected while attaching.", ready.bridge.transportFailure,
                    )
                }
                if (!ready.bridge.isOpen) {
                    throw AcpEnvironmentOfflineException(
                        clientConfig.environmentId, "ACP bridge disconnected while attaching.", ready.bridge.transportFailure,
                    )
                }
                attachment = active
                lastDisconnect = null
                publishConfig(active, ready.bridge.observedConfigOptions(active.externalSessionId).orEmpty())
            }
            if (envProvider is AcpBridgeDirectory) {
                deliverProjection(envProvider, active, checkNotNull(openedTransport?.bridgeId), initial)
            }
            currentCoroutineContext().ensureActive()
            val visible = synchronized(attachmentStateLock) {
                if (retired || process !== attempt || attachment !== active || !ready.bridge.isOpen) {
                    throw AcpEnvironmentOfflineException(clientConfig.environmentId)
                }
                attempt.attachJob = null
                delivered = true
                sessionConfig.value?.options.orEmpty()
            }
            return if (expectedExternalSessionId == null) {
                AcpAttachResult.Created(active.externalSessionId, visible, ready.opened.systemPromptDelivery)
            } else {
                AcpAttachResult.Resumed(active.externalSessionId, visible, ready.opened.systemPromptDelivery)
            }
        } finally {
            if (!delivered) {
                closeAttachmentLocked(
                    expectedProcess = attempt,
                    planned = true,
                    transportAlreadyClosed = true,
                    urgent = true,
                )
                val bridgeToClose = openedBridge
                if (bridgeToClose != null) {
                    bridgeToClose.closeWithCause(cleanupCause, urgent = true)
                    val primary = cleanupCause
                    if (primary != null) {
                        bridgeToClose.transportFailure?.suppressedExceptions?.forEach { cleanup ->
                            primary.addSuppressedIfSafe(cleanup)
                        }
                    }
                } else {
                    closeTransport(openedTransport, urgent = true)
                }
            }
        }
    }

    /**
     * Runs native ACP compaction in place. This deliberately does not close or recreate the
     * attachment: ACP returns an ordinary `end_turn` prompt result even when it emits no text.
     */
    internal suspend fun compactNative(
        externalSessionId: String,
        expectedModelTarget: String?,
        expectedModelSource: AcpConfigOptionSource? = expectedModelTarget?.let { AcpConfigOptionSource.PersistedOverride },
    ): AcpV1PromptResult {
        val active = mutex.withLock {
            attachment?.takeIf {
                it.externalSessionId == externalSessionId && isAttachmentCurrent(it)
            }
        } ?: throw attachmentInterrupted(externalSessionId)
        val isAgy = isAgyCommand(active.client.command)
        fun verifyAgyBeforeCompact() {
            if (isAgy) {
                requireAgyActiveModelReady(
                    client = active.client,
                    externalSessionId = externalSessionId,
                    observedOptions = active.bridge.observedConfigOptions(externalSessionId),
                    expectedModelTarget = expectedModelTarget,
                    expectedModelSource = expectedModelSource,
                    operation = "compactNative",
                )
            }
        }
        verifyAgyBeforeCompact()
        val result = try {
            active.bridge.compactNative(
                externalSessionId = externalSessionId,
                writeTimeoutMs = PromptWriteTimeoutMs,
            ) { verifyAgyBeforeCompact() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: AcpAttachFailure) {
            if (attachment !== active || !isAttachmentCurrent(active)) {
                throw attachmentInterrupted(externalSessionId, rejected)
            }
            throw rejected
        } catch (failure: Throwable) {
            if (attachment !== active || !isAttachmentCurrent(active)) {
                throw attachmentInterrupted(externalSessionId, failure)
            }
            throw failure
        }
        if (result.stopReason == "end_turn" && active.delivery == AcpSystemPromptDelivery.FallbackRequired) {
            val fallback = AcpPromptPart.Text(checkNotNull(active.systemPromptAppend))
            synchronized(attachmentStateLock) {
                if (attachment === active && fallback !in active.pendingFallbackParts) {
                    active.pendingFallbackParts = listOf(fallback) + active.pendingFallbackParts
                }
            }
        }
        return result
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

    internal fun requireAttachmentReady(client: AcpClientConfig, cwd: AgentCwd, externalSessionId: String) {
        if (!isAttachedTo(client, cwd, externalSessionId)) {
            throw attachmentInterrupted(externalSessionId)
        }
    }

    internal fun requireAgyReadyBeforeSend(
        client: AcpClientConfig,
        externalSessionId: String,
        expectedModelTarget: String?,
        expectedModelSource: AcpConfigOptionSource?,
        operation: String,
    ) {
        if (!isAgyCommand(client.command)) return
        val active = synchronized(attachmentStateLock) {
            attachment?.takeIf { it.externalSessionId == externalSessionId && isAttachmentCurrent(it) }
        } ?: throw AcpPromptNotAttemptedException(
            "ACP bridge attachment '$externalSessionId' is not ready before sending $operation.",
            attachmentInterrupted(externalSessionId),
        )
        requireAgyActiveModelReady(
            client = client,
            externalSessionId = externalSessionId,
            observedOptions = active.bridge.observedConfigOptions(externalSessionId),
            expectedModelTarget = expectedModelTarget,
            expectedModelSource = expectedModelSource,
            operation = operation,
        )
    }

    internal suspend fun prompt(
        externalSessionId: String,
        parts: List<AcpPromptPart>,
        preemptingControlChanges: Flow<Unit>,
        beforePrompt: suspend () -> Boolean = { true },
        beforeSendFinalCheck: suspend () -> Boolean = { true },
        beforeWireSend: suspend () -> Unit = {},
        onSendEntered: () -> Unit = {},
        onUpdate: (suspend (AcpV1SessionUpdate) -> Unit)? = null,
        onQuarantineRequired: suspend () -> Unit = {},
        canSendStopCancel: suspend () -> Boolean,
        canPreempt: suspend () -> Boolean = { false },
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
        val wireSendEnteredSignal = CompletableDeferred<Unit>()
        val promptSendCompletedSignal = CompletableDeferred<Unit>()
        val triggerChannel = Channel<Unit>(Channel.CONFLATED)

        val promptState = object {
            @Volatile var tPrompt: ComparableTimeMark? = null
            @Volatile var t0: ComparableTimeMark? = null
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
                writeTimeoutMs = PromptWriteTimeoutMs,
                gateLock = attachmentStateLock,
                beforeWireSend = beforeWireSend,
                onSendEntered = {
                    val gate = activeGate
                    if (onUpdate != null && gate != null) {
                        registerPromptUpdateHandler(expectedIdentity, gate, onUpdate)
                    }
                    promptState.tPrompt = timeSource.markNow()
                    wireSendEnteredSignal.complete(Unit)
                    onSendEntered()
                },
            ) { send, gate ->
                activeGate = gate
                synchronized(attachmentStateLock) {
                    requireCurrentAttachment()
                    active.activePromptGate = gate
                }
                if (!beforePrompt()) {
                    return@promptFenced false
                }
                if (!beforeSendFinalCheck()) {
                    return@promptFenced false
                }
                fun currentRequest() = synchronized(attachmentStateLock) {
                    !retired && process === expectedProcess && active.activePromptGate === gate &&
                        !gate.isSealed() && isAttachmentCurrent(active)
                }
                suspend fun evaluatePreemption(): Boolean {
                    if (!currentRequest()) return false
                    return canPreempt() && currentRequest()
                }
                suspend fun checkPreemption(): Boolean? = try {
                    evaluatePreemption()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (gate.tryFailOrTimeout(failure) {
                            if (attachment === active && active.activePromptGate === gate) {
                                active.plannedRetirement = true
                                attachment = null
                                process = null
                                mutableSessionConfig.value = null
                                if (activeUpdateHandler?.gate === gate) activeUpdateHandler = null
                            }
                        }
                    ) active.bridge.closeWithCause(failure)
                    null
                }
                if (!currentRequest()) return@promptFenced false

                // Pre-arm replayable observer before entering send(), and gate the single cancel
                // writer behind wireSendEnteredSignal so pre-send checks stay synchronous while no
                // hot-flow preemption event is dropped across beforeWireSend().
                observerJob = launch(start = CoroutineStart.UNDISPATCHED) {
                    preemptingControlChanges.collect {
                        triggerChannel.trySend(Unit)
                    }
                }
                cancelWriterJob = launch {
                    wireSendEnteredSignal.await()
                    if (gate.isSealed()) return@launch
                    while (!gate.isSealed()) {
                        triggerChannel.receiveCatching().getOrNull() ?: break
                        if (gate.isSealed()) break
                        if (!promptState.preemptionWon) {
                            val valid = checkPreemption() ?: break
                            if (!valid || gate.isSealed()) continue
                            promptState.preemptionWon = true
                            val wonAt = timeSource.markNow()
                            promptState.t0 = wonAt
                            budgetTimerJob = launch {
                                val elapsed = wonAt.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)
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
                                    if (retiredActive == null) closeTransport(retiredProcess?.transport, urgent = true)
                                }
                            }
                        }
                        // Wait for full prompt line completion before sending any cancel frame.
                        promptSendCompletedSignal.await()
                        if (gate.isSealed()) break

                        val firstWin = checkNotNull(promptState.t0)
                        val deltaMs = promptState.tPrompt
                            ?.let { (firstWin - it).inWholeMilliseconds.coerceAtLeast(0L) }
                            ?: 0L
                        val schedule = if (deltaMs < 100L) FastCancelBackoffMs else SteadyCancelBackoffMs
                        val minGapMs = schedule[1]
                        var lastWrite: ComparableTimeMark? = null
                        var slotIndex = 0

                        while (slotIndex < schedule.size && !gate.isSealed()) {
                            val elapsedFromT0 = firstWin.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)
                            if (elapsedFromT0 >= CancelTotalBudgetMs) break

                            if (slotIndex > 0) {
                                // Coalesce overdue slots without firing a burst, enforcing minGapMs.
                                while (slotIndex + 1 < schedule.size && elapsedFromT0 >= schedule[slotIndex + 1]) {
                                    slotIndex++
                                }
                                val slotTargetMs = schedule[slotIndex]
                                val lastWriteOffsetMs = lastWrite
                                    ?.let { (it - firstWin).inWholeMilliseconds.coerceAtLeast(0L) }
                                    ?: 0L
                                val minGapTargetMs = lastWriteOffsetMs + minGapMs
                                val waitMs = maxOf(slotTargetMs, minGapTargetMs) -
                                    firstWin.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)
                                if (waitMs > 0L) {
                                    val budgetRemaining = CancelTotalBudgetMs -
                                        firstWin.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)
                                    if (budgetRemaining <= 0L) break
                                    delay(minOf(waitMs, budgetRemaining))
                                }
                            }
                            if (gate.isSealed()) break
                            if (firstWin.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L) >= CancelTotalBudgetMs) break
                            if (attachment !== active || active.identity !== expectedIdentity || !isAttachmentCurrent(active)) break

                            val stillPreemptable = checkPreemption() ?: break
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
                                val stillValidAfterQuarantine = checkPreemption() ?: break
                                if (!stillValidAfterQuarantine || gate.isSealed()) break
                            }

                            val remainingBudget = CancelTotalBudgetMs -
                                firstWin.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)
                            if (remainingBudget <= 0L) break
                            val writeTimeoutMs = minOf(CancelWriteTimeoutMs, remainingBudget)

                            val enteredN = gate.tryEnterCancelWrite {
                                attachment === active &&
                                    active.identity === expectedIdentity &&
                                    active.bridge.isOpen
                            } ?: break

                            lastWrite = timeSource.markNow()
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
                                    lastWrite = timeSource.markNow()
                                }
                            }
                            slotIndex++
                        }
                        break
                    }
                }

                try {
                    send()
                } catch (_: PromptPreSendYield) {
                    return@promptFenced false
                } catch (failure: Throwable) {
                    if (!gate.isWireSendEntered()) {
                        gate.sealNotSent()
                        throw failure
                    }
                    // Partial/unknown write after wire send entered unless explicitly proved not attempted.
                    if (gate.failedWriteIsUnknown(failure)) {
                        active.bridge.closeWithCause(failure, urgent = true)
                        closeAttachmentLocked(
                            expectedIdentity = expectedIdentity,
                            expectedProcess = expectedProcess,
                            transportAlreadyClosed = true,
                            urgent = true,
                        )
                    }
                    if (failure is CancellationException ||
                        failure is AcpPromptNotAttemptedException ||
                        failure is AcpAttachFailure
                    ) throw failure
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
                if (gate != null && !gate.isWireSendEntered()) {
                    gate.sealNotSent()
                } else {
                    // Explicit Stop (A34): only if original lease still held, prompt send completed,
                    // R is still undecided, and no prior cancel write was entered (n == 0).
                    if (gate != null &&
                        !gate.isSealed() &&
                        gate.isPromptSendCompleted() &&
                        gate.cancelWritesEnteredSnapshot() == 0
                    ) {
                        try {
                            withTimeoutOrNull(CancelWriteTimeoutMs) {
                                val held = try {
                                    canSendStopCancel()
                                } catch (_: Exception) {
                                    false
                                }
                                if (!held || !currentCoroutineContext().isActive) return@withTimeoutOrNull
                                gate.tryEnterCancelWrite {
                                    attachment === active && active.identity === expectedIdentity && active.bridge.isOpen
                                } ?: return@withTimeoutOrNull
                                try {
                                    active.bridge.sendCancelLineRaw(externalSessionId)
                                } finally {
                                    gate.finishCancelWrite(succeeded = false)
                                }
                            }
                        } catch (failure: Exception) {
                            AcpHandleLogger.debug(failure) {
                                "Could not send ACP Stop cancel for $externalSessionId; closing bridge."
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
            }
            throw cancelled
        } finally {
            withContext(NonCancellable) {
                budgetTimerJob?.cancelAndJoin()
                observerJob?.cancelAndJoin()
                triggerChannel.close()
                cancelWriterJob?.cancelAndJoin()
                activeGate?.let { gate ->
                    if (!gate.isWireSendEntered()) gate.sealNotSent()
                    clearPromptUpdateHandler(gate)
                    synchronized(attachmentStateLock) {
                        if (active.activePromptGate === gate) active.activePromptGate = null
                    }
                }
            }
        }
    }

    internal class LiveWrites {
        val changed = mutableSetOf<String>()
        var pending: String? = null
    }

    /** Report the durable decision before any fallible post-commit work. Silence means unknown. */
    internal suspend fun <T> withLiveConfigOptions(
        client: AcpClientConfig,
        cwd: AgentCwd,
        externalSessionId: String,
        previous: AgentRunnerSettings.Acp,
        target: AgentRunnerSettings.Acp,
        beforeWrite: suspend () -> Unit,
        commit: suspend (report: (AcpConfigCommit) -> Unit) -> T,
    ): T {
        val active = attachment ?: return commit {}
        val writes = LiveWrites()
        var decision = AcpConfigCommit.NotCommitted
        try {
            reconcileConfigOverrides(
                client, cwd, externalSessionId, target.providerConfig.configOverrides, target.frozenDefaultModel,
                writes, active.identity, beforeWrite,
            )
            currentCoroutineContext().ensureActive()
            decision = AcpConfigCommit.Unknown
            return commit { decision = it }
        } catch (failure: Throwable) {
            // A lost owner can retire its attachment, but cannot write even the old options.
            if (decision == AcpConfigCommit.NotCommitted &&
                (failure !is Exception || failure.isProviderWriteOwnershipLost())
            ) decision = AcpConfigCommit.Unknown
            throw failure
        } finally {
            if (decision != AcpConfigCommit.Committed && (writes.pending != null || writes.changed.isNotEmpty())) {
                var restored = false
                try {
                    if (decision == AcpConfigCommit.NotCommitted && writes.pending == null &&
                        currentCoroutineContext().isActive && isAttachmentCurrent(active)
                    ) {
                        val old = previous.providerConfig.configOverrides.toMutableMap()
                        previous.frozenDefaultModel?.let { old.putIfAbsent("model", it) }
                        if (old.keys.containsAll(writes.changed)) {
                            beforeWrite()
                            reconcileConfigOverrides(
                                client, cwd, externalSessionId, old.filterKeys { it in writes.changed },
                                expectedIdentity = active.identity, beforeWrite = beforeWrite,
                            )
                            restored = currentCoroutineContext().isActive && isAttachmentCurrent(active) && writes.changed.all { id ->
                                active.bridge.knownConfigOptionValue(externalSessionId, id) == old.getValue(id)
                            }
                        }
                    }
                } catch (failure: Exception) {
                    if (failure.isProviderWriteOwnershipLost()) throw failure
                    AcpHandleLogger.debug(failure) { "Could not verify restoration of ACP options; retiring attachment." }
                } finally {
                    if (!restored) closeAttachmentLocked(expectedIdentity = active.identity, planned = true, urgent = true)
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
        frozenDefaultModel: String? = null,
        writes: LiveWrites? = null,
        expectedIdentity: Any? = null,
        beforeWrite: suspend () -> Unit,
    ): List<AcpConfigOption>? = mutex.withLock {
        val active = attachment ?: return@withLock null
        if (expectedIdentity != null && active.identity !== expectedIdentity) return@withLock null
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
        if (isAgyCommand(client.command)) {
            val liveCatalog = listModels(active.bridge.observedConfigOptions(active.externalSessionId))
            if (liveCatalog.isEmptyCatalog) {
                closeAttachmentLocked(expectedIdentity = active.identity, planned = true, urgent = true)
                throw buildEmptyModelCatalogFailure(
                    operation = "reconcileLiveConfigOptions",
                    client = client,
                    externalSessionId = active.externalSessionId,
                    catalog = liveCatalog,
                    retryable = false,
                )
            }
        }
        reconcileConfigOverrides(
            active = active,
            overrides = overrides,
            frozenDefaultModel = frozenDefaultModel,
            requireActiveModelAtEnd = false,
            operation = "reconcileLiveConfigOptions",
            writes = writes,
            beforeWrite = beforeWrite,
        )
    }

    private suspend fun reconcileConfigOverrides(
        active: LiveAttachment,
        overrides: Map<String, String>,
        frozenDefaultModel: String?,
        requireActiveModelAtEnd: Boolean,
        operation: String,
        writes: LiveWrites? = null,
        beforeWrite: suspend () -> Unit,
    ): List<AcpConfigOption> {
        val isAgy = isAgyCommand(active.client.command)
        val planned = buildConfigPlan(
            clientConfig = active.client,
            configOverrides = overrides,
            frozenDefaultModel = frozenDefaultModel,
            includeDefaults = false,
            includeAgyFixedMode = false,
            isAgy = isAgy,
        )
        fun requireCurrent() {
            if (!isAttachmentCurrent(active)) throw attachmentInterrupted(active.externalSessionId)
        }
        try {
            requireCurrent()
            val wroteOption = applyConfigPlan(
                client = active.client,
                bridge = active.bridge,
                externalSessionId = active.externalSessionId,
                operation = operation,
                entries = planned,
                isAgy = isAgy,
                requireActiveModelAtEnd = requireActiveModelAtEnd,
                liveAttachment = active,
                writes = writes,
                onStage = {},
                beforeWrite = beforeWrite,
                afterWriteCheck = ::requireCurrent,
            )
            return sessionConfig.value?.options.orEmpty().also {
                if (wroteOption) cacheOptions(active.client, it)
            }
        } catch (failure: Exception) {
            if (failure.isProviderWriteOwnershipLost()) throw failure
            if (failure is AcpAttachFailure) {
                // Only rewrite to attachmentInterrupted if handle retired or env offline/gen changed;
                // never overwrite active timeout or confirmed rejection due to !bridge.isOpen / EOF.
                if (!isLiveEnvironmentOnlineAndSameGeneration(active)) {
                    throw attachmentInterrupted(active.externalSessionId, failure)
                }
                if (failure.stage == AcpAttachStageEmptyCatalog) {
                    closeAttachmentLocked(expectedIdentity = active.identity, planned = true, urgent = true)
                }
                throw failure
            }
            if (!isAttachmentCurrent(active) || isDisconnectError(failure)) {
                throw attachmentInterrupted(active.externalSessionId, failure)
            }
            throw failure
        }
    }

    private suspend fun applyConfigPlan(
        client: AcpClientConfig,
        bridge: AcpV1Bridge,
        externalSessionId: String,
        operation: String,
        entries: List<PlannedConfigOption>,
        isAgy: Boolean,
        requireActiveModelAtEnd: Boolean,
        liveAttachment: LiveAttachment?,
        writes: LiveWrites? = null,
        onStage: (String) -> Unit,
        beforeWrite: suspend () -> Unit,
        afterWriteCheck: () -> Unit,
        runColdWrite: suspend (String, suspend () -> AcpConfigOptionWriteOutcome) -> AcpConfigOptionWriteOutcome = { _, write -> write() },
    ): Boolean {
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
        } else {
            entries
        }
        var wroteOption = false
        var verifiedModelForDependents = false

        for (entry in ordered) {
            val cfgId = entry.id
            val targetValue = entry.value
            val source = entry.source
            val mustFail = entry.required(isAgy)

            if (source != AcpConfigOptionSource.AgyFixedMode) {
                val currentObservedOptions = bridge.observedConfigOptions(externalSessionId)
                val optionMeta = currentObservedOptions?.lastOrNull { it.id == cfgId }
                val availableChoices = optionMeta?.validChoiceValues().orEmpty()
                val observedValue = bridge.knownConfigOptionValue(externalSessionId, cfgId)

                if (targetValue.isBlank()) {
                    if (mustFail) {
                        val detail = when (source) {
                            AcpConfigOptionSource.FrozenDefault ->
                                "Session frozen default model is blank; select another model explicitly or unset the session model."
                            AcpConfigOptionSource.RuntimeDefault ->
                                "ACP client default model is blank; update the client default model."
                            else ->
                                "Target value for ACP config option '$cfgId' must not be blank."
                        }
                        throw buildConfigOptionRejection(
                            operation = operation,
                            client = client,
                            source = source,
                            optionKey = cfgId,
                            targetValue = targetValue,
                            observedValue = observedValue,
                            availableValues = availableChoices,
                            detail = detail,
                        )
                    }
                    AcpHandleLogger.warn {
                        redactMcpDiagnostic(
                            "Ignoring blank ${source.label} '$cfgId' for client '${client.id}' on environment '${client.environmentId}'.",
                        ).withoutNul()
                    }
                    continue
                }

                if (entry.unavailable(isAgy, availableChoices)) {
                    if (mustFail) {
                        val detail = when (source) {
                            AcpConfigOptionSource.FrozenDefault ->
                                "Session frozen default model '$targetValue' is not available on this bridge; select another model explicitly or unset the session model."
                            AcpConfigOptionSource.RuntimeDefault ->
                                "ACP client default model '$targetValue' is not available on this bridge; update the client default model."
                            else ->
                                "Target value '$targetValue' for ACP config option '$cfgId' is not in this bridge's available choices."
                        }
                        throw buildConfigOptionRejection(
                            operation = operation,
                            client = client,
                            source = source,
                            optionKey = cfgId,
                            targetValue = targetValue,
                            observedValue = observedValue,
                            availableValues = availableChoices,
                            detail = detail,
                        )
                    }
                    AcpHandleLogger.warn {
                        redactMcpDiagnostic(
                            "Ignoring unavailable ${source.label} '$cfgId'='$targetValue' for client '${client.id}' " +
                                "on environment '${client.environmentId}'; available=${formatAvailableChoices(availableChoices)}.",
                        ).withoutNul()
                    }
                    continue
                }
            }

            if (bridge.knownConfigOptionValue(externalSessionId, cfgId) == targetValue) {
                continue
            }

            if (isAgy && cfgId != "model" && cfgId != "mode" && !verifiedModelForDependents) {
                requireAgyActiveModelReady(
                    client = client,
                    externalSessionId = externalSessionId,
                    observedOptions = bridge.observedConfigOptions(externalSessionId),
                    expectedModelTarget = modelEntry?.value,
                    expectedModelSource = modelEntry?.source,
                    operation = operation,
                )
                verifiedModelForDependents = true
            }

            val stageName = "config_option:$cfgId"
            onStage(stageName)
            beforeWrite()
            currentCoroutineContext().ensureActive()
            afterWriteCheck()

            writes?.pending = cfgId
            val writeOutcome = try {
                if (liveAttachment != null) {
                    var timedOutStillOnline = false
                    val outcome = withContext(NonCancellable) {
                        withLiveConfigBudget(write = {
                            bridge.setConfigOptionDetailed(externalSessionId, cfgId, targetValue)
                        }) {
                            // Unconditionally retire and urgently close the unknown-outcome
                            // attachment inside NonCancellable before checking parent cancellation,
                            // and never depend on bridge.isOpen / isAttachmentCurrent.
                            timedOutStillOnline = isLiveEnvironmentOnlineAndSameGeneration(liveAttachment)
                            closeAttachmentLocked(
                                expectedIdentity = liveAttachment.identity,
                                planned = timedOutStillOnline,
                                transportAlreadyClosed = true,
                                urgent = true,
                            )
                            liveAttachment.bridge.closeWithCause(urgent = true)
                        }
                    }
                    if (outcome == null) {
                        currentCoroutineContext().ensureActive()
                        if (timedOutStillOnline && isLiveEnvironmentOnlineAndSameGeneration(liveAttachment)) {
                            throw buildAttachFailure(
                                operation = operation,
                                stage = stageName,
                                client = client,
                                detail = "timed out waiting for live config option '$cfgId' write after $LiveConfigWriteTimeoutMs ms",
                                retryable = false,
                            )
                        }
                        throw attachmentInterrupted(externalSessionId)
                    }
                    outcome
                } else {
                    runColdWrite(stageName) {
                        bridge.setConfigOptionDetailed(externalSessionId, cfgId, targetValue)
                    }
                }
            } catch (rpcEx: AcpRpcException) {
                writes?.pending = null
                val latestOptions = bridge.observedConfigOptions(externalSessionId)
                val latestChoices = latestOptions?.lastOrNull { it.id == cfgId }?.validChoiceValues().orEmpty()
                val latestObserved = bridge.knownConfigOptionValue(externalSessionId, cfgId)

                if (isAgy && cfgId == "model") {
                    val latestCatalog = listModels(latestOptions)
                    if (latestCatalog.isEmptyCatalog && isAgyModelParamRejection(rpcEx)) {
                        throw buildEmptyModelCatalogFailure(
                            operation = operation,
                            client = client,
                            externalSessionId = externalSessionId,
                            catalog = latestCatalog,
                            retryable = true,
                            rpcCause = rpcEx,
                        )
                    }
                }

                if (mustFail) {
                    val detail = when (source) {
                        AcpConfigOptionSource.FrozenDefault ->
                            "Session frozen default model '$targetValue' was rejected by this bridge; select another model explicitly or unset the session model."
                        AcpConfigOptionSource.RuntimeDefault ->
                            "ACP client default model '$targetValue' was rejected; update the client default model."
                        else ->
                            "ACP session rejected config option '$cfgId'."
                    }
                    throw buildConfigOptionRejection(
                        operation = operation,
                        client = client,
                        source = source,
                        optionKey = cfgId,
                        targetValue = targetValue,
                        observedValue = latestObserved,
                        availableValues = latestChoices,
                        detail = detail,
                        rpcCause = rpcEx,
                    )
                }
                AcpHandleLogger.warn {
                    redactMcpDiagnostic(
                        "Ignoring unsupported ${source.label} '$cfgId' for client '${client.id}' on environment '${client.environmentId}': " +
                            formatMcpDiagnostic(rpcEx),
                    ).withoutNul()
                }
                continue
            }

            writes?.changed?.add(cfgId)
            writes?.pending = null
            afterWriteCheck()
            wroteOption = true

            val freshObserved = writeOutcome.freshObservedValue
            if (freshObserved != null && freshObserved != targetValue) {
                val latestOptions = bridge.observedConfigOptions(externalSessionId)
                val latestChoices = latestOptions?.lastOrNull { it.id == cfgId }?.validChoiceValues().orEmpty()
                if (mustFail) {
                    val detail = when (source) {
                        AcpConfigOptionSource.FrozenDefault ->
                            "Session frozen default model '$targetValue' was not applied (observed '$freshObserved'); select another model explicitly or unset the session model."
                        AcpConfigOptionSource.RuntimeDefault ->
                            "ACP client default model '$targetValue' was not applied (observed '$freshObserved'); update the client default model."
                        else ->
                            "ACP session did not apply config option '$cfgId': expected '$targetValue', observed '$freshObserved'."
                    }
                    throw buildConfigOptionRejection(
                        operation = operation,
                        client = client,
                        source = source,
                        optionKey = cfgId,
                        targetValue = targetValue,
                        observedValue = freshObserved,
                        availableValues = latestChoices,
                        detail = detail,
                    )
                }
                AcpHandleLogger.warn {
                    redactMcpDiagnostic(
                        "Ignoring ${source.label} '$cfgId' mismatch for client '${client.id}' on environment '${client.environmentId}': " +
                            "expected '$targetValue', observed '$freshObserved'.",
                    ).withoutNul()
                }
            }
        }

        if (isAgy && requireActiveModelAtEnd) {
            requireAgyActiveModelReady(
                client = client,
                externalSessionId = externalSessionId,
                observedOptions = bridge.observedConfigOptions(externalSessionId),
                expectedModelTarget = modelEntry?.value,
                expectedModelSource = modelEntry?.source,
                operation = operation,
            )
        }
        return wroteOption
    }

    private suspend fun cacheOptions(client: AcpClientConfig, options: List<AcpConfigOption>) {
        if (options.isEmpty()) return
        if (isAgyCommand(client.command) && listModels(options).isEmptyCatalog) return
        try {
            val owner = activeOwner(agentId) ?: return
            configService.cacheClientConfigOptions(owner, client, options)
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
        val matching = synchronized(attachmentStateLock) {
            val launched = process ?: return@synchronized null
            if (launched.environmentId != environmentId) return@synchronized null
            launched.disconnectedDuringOpen.add(generation)
            launched.takeIf { it.generation == generation }
        } ?: return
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

    internal fun currentLiveAttachment(invocationId: String, envId: String, generation: Long): LiveAcpAttachment? =
        synchronized(attachmentStateLock) {
            val current = attachment ?: return@synchronized null
            if (retired || process?.invocationId != invocationId || current.invocationId != invocationId ||
                current.client.environmentId != envId || current.generation != generation || !isAttachmentCurrent(current)
            ) return@synchronized null
            LiveAcpAttachment(agentId, invocationId, envId, generation, current.attachmentGeneration)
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
        urgent: Boolean = interruption != null,
    ) {
        val (current, launched) = synchronized(attachmentStateLock) {
            if (expectedProcess != null && process !== expectedProcess) return
            if (expectedIdentity != null && attachment?.identity !== expectedIdentity) return
            if (expectedGate != null && attachment?.activePromptGate !== expectedGate) return
            if (permanently) {
                retired = true
                if (retiredInterruption == null) retiredInterruption = interruption
            }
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
            if (current != null) current.bridge.closeWithCause(interruption, urgent = urgent)
            else closeTransport(launched?.transport, urgent = urgent)
        }
    }

    private fun closeTransport(transport: AcpTransport?, urgent: Boolean = false) {
        try {
            if (urgent && transport is RemoteAcpTransport) {
                transport.closeUrgently()
            } else {
                transport?.close()
            }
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

    private fun isLiveEnvironmentOnlineAndSameGeneration(current: LiveAttachment): Boolean {
        if (synchronized(attachmentStateLock) { retired }) return false
        val env = envProvider.resolveEnvironmentById(current.client.environmentId) ?: return false
        return env.online &&
            (expectedGeneration == null || env.generation == expectedGeneration) &&
            (env.generation == null || env.generation == current.generation)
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
        internal fun buildConfigPlan(
            clientConfig: AcpClientConfig,
            configOverrides: Map<String, String>,
            frozenDefaultModel: String?,
            includeDefaults: Boolean,
            includeAgyFixedMode: Boolean,
            isAgy: Boolean,
        ): List<PlannedConfigOption> = buildList {
            val (model, source) = resolveExpectedAcpModel(
                configOverrides, frozenDefaultModel, clientConfig.defaults, allowRuntimeDefault = includeDefaults,
            )
            if (model != null && source != null) add(PlannedConfigOption("model", model, source))
            for ((id, value) in configOverrides) {
                if (id == "model" || (isAgy && id == "mode")) continue
                add(PlannedConfigOption(id, value, AcpConfigOptionSource.PersistedOverride))
            }
            if (includeDefaults) {
                for ((id, value) in clientConfig.defaults) {
                    if (id == "model" || id in configOverrides || (isAgy && id == "mode")) continue
                    add(PlannedConfigOption(id, value, AcpConfigOptionSource.RuntimeDefault))
                }
            }
            if (isAgy && includeAgyFixedMode) {
                add(PlannedConfigOption("mode", "accept-edits", AcpConfigOptionSource.AgyFixedMode))
            }
        }

        // Only after checking environment generation: later EOF is secondary evidence.
        internal inline fun confirmedOnlineFailure(failure: Throwable, eof: () -> Throwable?): AcpAttachFailure? {
            if (failure !is AcpAttachFailure) return null
            eof()?.let { failure.addSuppressedIfSafe(it) }
            return failure
        }

        private const val ExternalMissingSubjectNoun = "(?:session|conversation)"
        private const val NonSessionChildSubject =
            "(?:model|config(?:uration)?|resource|option|tool|file|path|command|method|workspace|dir(?:ectory)?|client|provider|permission|token|key|endpoint|route|handler)"
        private val ExternalMissingPatterns = listOf(
            Regex("""\b${ExternalMissingSubjectNoun}[_-]not[_-]found\b""", RegexOption.IGNORE_CASE),
            Regex("""\b(?:unknown|no\s+such)\s+(?:external\s+|acp\s+)?${ExternalMissingSubjectNoun}\b""", RegexOption.IGNORE_CASE),
            Regex(
                """\b${ExternalMissingSubjectNoun}\b(?:\s+id)?(?:\s*:\s*|\s+)(?:(?!${NonSessionChildSubject}\b)(?:['"`][^\s'"`]+['"`]|[A-Za-z0-9_.:@/-]+)\s+)?(?:(?:is|was)\s+not\s+found|not\s+found|(?:could|can)\s*not\s+be\s+found|can't\s+be\s+found|does\s+not\s+exist|doesn't\s+exist)\b""",
                RegexOption.IGNORE_CASE,
            ),
            Regex(
                """\b(?:could\s+not|cannot|can't|failed\s+to|unable\s+to)\s+find\s+(?:the\s+)?(?:external\s+|acp\s+)?${ExternalMissingSubjectNoun}\b(?!\s+${NonSessionChildSubject}\b)""",
                RegexOption.IGNORE_CASE,
            ),
        )

        internal fun isExternalMissingError(failure: AcpRpcException): Boolean {
            if (failure.code == MethodNotFound || failure.code == InvalidParams) return false
            val message = failure.rpcMessage
            return ExternalMissingPatterns.any { it.containsMatchIn(message) }
        }

        internal fun isDisconnectError(failure: Throwable): Boolean {
            if (failure is AcpCancelTimeoutException || failure is AcpAttachFailure) return false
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
