package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentruntime.contract.LiveAcpAttachment
import io.github.stream29.kodex.agentstate.contract.AcpPreemptDecision
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentturn.contract.AcpPromptScope

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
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
import kotlin.time.Duration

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

internal data class AcpPromptPrefixPlan(
    val fallbackParts: List<String>,
    val runtimeStateDelta: String?,
) {
    val allTextParts: List<AcpPromptPart.Text>
        get() = buildList(fallbackParts.size + if (runtimeStateDelta != null) 1 else 0) {
            fallbackParts.forEach { add(AcpPromptPart.Text(it)) }
            runtimeStateDelta?.let { add(AcpPromptPart.Text(it)) }
        }
}

internal val DefaultAttachmentGenerationSequence: () -> Long = java.util.concurrent.atomic.AtomicLong()::incrementAndGet

internal class AcpPromptAttempt(val host: ProviderHost, val epoch: io.github.stream29.kodex.agentstorage.contract.RevertClock) {
    var opened: AcpPromptScope? = null
    var winner: Pair<AwaitId, String>? = null
    var cancelWriteAttempted = false
    var cancelFailed = false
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
    private var retiredInterruption: RecoverableTurnInterruptionException? = null
    private val normalizedAskCalls = LinkedHashSet<Pair<String, String>>()

    private class LiveAttachment(
        val invocationId: String?,
        val attachmentGeneration: Long,
        val client: AcpClientConfig,
        val generation: Long,
        val cwd: String,
        val externalSessionId: String,
        val bridge: AcpV1Bridge,
        val identity: Any,
        val appliedSystemPromptAppend: String?,
        val delivery: AcpSystemPromptDelivery,
        var pendingFallbackParts: List<String>,
        var lastDeliveredRuntimeState: String? = null,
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

    internal fun planPromptPrefix(
        expectedIdentity: Any?,
        runtimeStateDelta: String?,
    ): AcpPromptPrefixPlan = synchronized(attachmentStateLock) {
        val active = attachment?.takeIf { expectedIdentity != null && it.identity === expectedIdentity }
            ?: return AcpPromptPrefixPlan(emptyList(), null)
        val deltaToSend = if (
            active.delivery != AcpSystemPromptDelivery.Disabled &&
            runtimeStateDelta != null &&
            active.lastDeliveredRuntimeState != runtimeStateDelta
        ) {
            runtimeStateDelta
        } else {
            null
        }
        AcpPromptPrefixPlan(
            fallbackParts = active.pendingFallbackParts,
            runtimeStateDelta = deltaToSend,
        )
    }

    internal fun markPromptPrefixSent(
        expectedIdentity: Any?,
        sentPlan: AcpPromptPrefixPlan,
    ) {
        if (expectedIdentity == null) return
        synchronized(attachmentStateLock) {
            val active = attachment?.takeIf { it.identity === expectedIdentity } ?: return
            if (sentPlan.fallbackParts.isNotEmpty() && active.pendingFallbackParts == sentPlan.fallbackParts) {
                active.pendingFallbackParts = emptyList()
            }
            if (sentPlan.runtimeStateDelta != null) {
                active.lastDeliveredRuntimeState = sentPlan.runtimeStateDelta
            }
        }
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

    internal suspend fun closeAttachmentIfSessionMatches(
        clientConfigId: String,
        cwd: AgentCwd,
        externalSessionId: String,
    ): Boolean = mutex.withLock {
        val active = attachment ?: return@withLock false
        if (active.client.id == clientConfigId &&
            active.client.environmentId == cwd.environmentId &&
            active.cwd == cwd.path &&
            active.externalSessionId == externalSessionId
        ) {
            closeAttachmentLocked(expectedIdentity = active.identity, planned = true)
            true
        } else {
            false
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
            val appliedSystemPromptAppend: String?,
        ) : ColdAttachWorkResult

        data class ExternalMissing(
            val externalSessionId: String,
            val cause: AcpRpcException,
        ) : ColdAttachWorkResult
    }

    private data class PlannedConfigOption(
        val id: String,
        val value: String,
        val source: AcpConfigOptionSource,
    )

    public suspend fun ensureAttached(
        clientConfig: AcpClientConfig,
        cwd: String,
        expectedExternalSessionId: String?,
        configOverrides: Map<String, String>,
        newSessionHistoryPrompt: String? = null,
        staticSystemPrompt: String? = null,
    ): AcpAttachResult = ensureAttached(
        clientConfig = clientConfig,
        cwd = cwd,
        expectedExternalSessionId = expectedExternalSessionId,
        configOverrides = configOverrides,
        newSessionHistoryPrompt = newSessionHistoryPrompt,
        staticSystemPrompt = staticSystemPrompt,
        coldAttachRemaining = null,
        attemptNumber = 1,
        totalElapsed = Duration.ZERO,
    )

    internal suspend fun ensureAttached(
        clientConfig: AcpClientConfig,
        cwd: String,
        expectedExternalSessionId: String?,
        configOverrides: Map<String, String>,
        newSessionHistoryPrompt: String? = null,
        staticSystemPrompt: String? = null,
        coldAttachRemaining: Duration?,
        attemptNumber: Int = 1,
        totalElapsed: Duration = Duration.ZERO,
    ): AcpAttachResult = try {
        mutex.withLock {
            coroutineScope {
                attach(
                    clientConfig = clientConfig,
                    cwd = cwd,
                    expectedExternalSessionId = expectedExternalSessionId,
                    configOverrides = configOverrides,
                    newSessionHistoryPrompt = newSessionHistoryPrompt,
                    staticSystemPrompt = staticSystemPrompt,
                    coldAttachRemaining = coldAttachRemaining,
                    attemptNumber = attemptNumber,
                    totalElapsed = totalElapsed,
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
        newSessionHistoryPrompt: String?,
        staticSystemPrompt: String?,
        coldAttachRemaining: Duration?,
        attemptNumber: Int,
        totalElapsed: Duration,
    ): AcpAttachResult {
        val env = envProvider.requireOnlineEnvironment(clientConfig.environmentId)
        if (expectedGeneration != null && env.generation != expectedGeneration) {
            throw AcpEnvironmentOfflineException(clientConfig.environmentId, "The ACP environment connection changed.")
        }
        val isAgy = isAgyCommand(clientConfig.command)
        val operation = if (expectedExternalSessionId == null) "newSession" else "resumeSession"
        val desiredStaticAppend = if (injectKodexSystemPrompt) {
            staticSystemPrompt ?: renderAcpSystemPromptAppend(loadAgentPath())
        } else {
            null
        }
        val current = attachment
        if (current != null &&
            isAttachmentCurrent(current) &&
            current.client.id == clientConfig.id &&
            current.client.launchKey() == clientConfig.launchKey() &&
            current.cwd == cwd &&
            expectedExternalSessionId != null &&
            current.externalSessionId == expectedExternalSessionId &&
            current.appliedSystemPromptAppend == desiredStaticAppend
        ) {
            // Reused fast path runs outside cold-attach timeout so existing live NonCancellable
            // config writes are never truncated by the cold-attach budget.
            if (isAgy) {
                val liveCatalog = inspectAgyModelCatalog(current.bridge.observedConfigOptions(current.externalSessionId))
                if (liveCatalog.isEmptyCatalog) {
                    closeAttachmentLocked(expectedIdentity = current.identity, planned = true)
                    throw buildEmptyModelCatalogException(
                        operation = "reusedSession",
                        client = clientConfig,
                        externalSessionId = current.externalSessionId,
                        catalog = liveCatalog,
                        attempts = attemptNumber,
                        elapsedMs = totalElapsed.inWholeMilliseconds,
                    )
                }
            }
            val options = reconcileConfigOverrides(
                active = current,
                overrides = configOverrides,
                requireActiveModelAtEnd = true,
                operation = "reusedSession",
                beforeWrite = {},
            )
            return AcpAttachResult.Reused(current.externalSessionId, options, current.delivery)
        }

        closeAttachmentLocked(planned = true)

        if (coldAttachRemaining != null && coldAttachRemaining <= Duration.ZERO) {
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
            throw buildColdAttachTimeoutException(
                operation = operation,
                stage = "before_open",
                client = clientConfig,
                attempts = attemptNumber,
                elapsedMs = totalElapsed.inWholeMilliseconds,
                budgetMs = AgyColdAttachBudgetMs,
            )
        }

        val attempt = Process(
            environmentId = clientConfig.environmentId,
            generation = env.generation,
            invocationId = if (registryManaged && agentId != null) UUID.randomUUID().toString() else null,
            attachJob = currentCoroutineContext()[Job],
        )
        synchronized(attachmentStateLock) {
            if (retired) {
                throw copyRetiredInterruption(retiredInterruption)
            }
            process = attempt
        }

        val attemptStartMs = monotonicTimeMs()
        fun currentTotalElapsedMs(): Long =
            totalElapsed.inWholeMilliseconds + (monotonicTimeMs() - attemptStartMs).coerceAtLeast(0L)

        var stage = "open_transport"
        var openedTransport: AcpTransport? = null
        var openedBridge: AcpV1Bridge? = null
        var delivered = false
        var cleanupCause: Throwable? = null
        var cleanupPlanned = false

        suspend fun translateColdAttachTimeout(cause: TimeoutCancellationException?): Nothing {
            currentCoroutineContext().ensureActive()
            val retiredNow = synchronized(attachmentStateLock) {
                if (retired) retiredInterruption ?: RecoverableTurnInterruptionException("ACP bridge has been retired.")
                else null
            }
            if (retiredNow != null) {
                throw copyRetiredInterruption(retiredNow, cause)
            }
            val envNow = envProvider.resolveEnvironmentById(clientConfig.environmentId)
            val processStillCurrent = synchronized(attachmentStateLock) { process === attempt }
            val expectedEnvGen = attempt.generation ?: env.generation
            val sameGen = envNow?.online == true &&
                (expectedGeneration == null || envNow.generation == expectedGeneration) &&
                (expectedEnvGen == null || envNow.generation == null || envNow.generation == expectedEnvGen)
            val disconnectedGen = synchronized(attachmentStateLock) {
                (expectedEnvGen != null && expectedEnvGen in attempt.disconnectedDuringOpen) ||
                    (envNow?.generation != null && envNow.generation in attempt.disconnectedDuringOpen)
            }
            val bridgeNow = openedBridge
            val transportNow = openedTransport
            val bridgeFailed = bridgeNow?.transportFailure != null || (bridgeNow != null && !bridgeNow.isOpen)
            val transportClosed = bridgeNow == null && transportNow != null && !transportNow.isOpen
            if (!processStillCurrent || !sameGen || disconnectedGen || bridgeFailed || transportClosed) {
                throw AcpEnvironmentOfflineException(
                    environmentId = clientConfig.environmentId,
                    message = "ACP bridge disconnected while attaching session.",
                    cause = bridgeNow?.transportFailure ?: cause,
                )
            }
            val timeoutEx = buildColdAttachTimeoutException(
                operation = operation,
                stage = stage,
                client = clientConfig,
                attempts = attemptNumber,
                elapsedMs = currentTotalElapsedMs(),
                budgetMs = if (coldAttachRemaining != null || isAgy) AgyColdAttachBudgetMs else null,
                cause = cause,
            )
            cleanupPlanned = true
            cleanupCause = timeoutEx
            throw timeoutEx
        }

        suspend fun executeColdAttachWork(): ColdAttachWorkResult {
            // Never mutate this.attachment, never call publishConfig, and never set delivered = true
            // inside the timed cold-attach work block.
            val invocationId = attempt.invocationId
            val (generation, transport) = if (agentId != null && invocationId != null) {
                envProvider.openTransport(clientConfig.environmentId, clientConfig.command, clientConfig.args, agentId, invocationId)
            } else {
                envProvider.openTransport(clientConfig.environmentId, clientConfig.command, clientConfig.args, agentId)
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
            openedBridge = bridge
            // The reader must publish the transport cause before attachment cleanup runs.
            bridge.onReaderEnd { closeAttachmentLocked(expectedProcess = attempt, transportAlreadyClosed = true) }

            // Run initialize strictly outside both narrow session/new and session/resume catches
            // so initialize RPC errors (even containing "not found") are never misclassified as
            // ExternalMissing or session/new retries.
            stage = "initialize"
            try {
                bridge.ensureInitialized()
            } catch (failure: AcpRpcException) {
                throw buildInitializeRejectedException(
                    operation = operation,
                    client = clientConfig,
                    attempts = attemptNumber,
                    elapsedMs = currentTotalElapsedMs(),
                    rpcCause = failure,
                )
            }

            stage = if (expectedExternalSessionId == null) "session_new" else "session_resume"
            val opened = if (expectedExternalSessionId == null) {
                // When injectKodexSystemPrompt == false (Disabled), append MUST be strictly null;
                // newSessionHistoryPrompt is delivered via pendingFallbackParts on the first prompt.
                val append = if (desiredStaticAppend != null) {
                    listOfNotNull(desiredStaticAppend, newSessionHistoryPrompt).joinToString("\n\n")
                } else {
                    null
                }
                try {
                    bridge.newSession(cwd, append)
                } catch (failure: AcpRpcException) {
                    throw buildSessionNewRejectedException(
                        client = clientConfig,
                        attempts = attemptNumber,
                        elapsedMs = currentTotalElapsedMs(),
                        rpcCause = failure,
                        retryableAgyInternalError = isRetryableAgySessionNewInternalError(clientConfig, failure),
                    )
                }
            } else {
                try {
                    bridge.resumeSession(expectedExternalSessionId, cwd, desiredStaticAppend)
                } catch (failure: AcpRpcException) {
                    if (!isExternalMissingError(failure)) throw failure
                    return ColdAttachWorkResult.ExternalMissing(expectedExternalSessionId, failure)
                }
            }
            if (isAgy) {
                stage = "inspect_catalog"
                val openCatalog = inspectAgyModelCatalog(bridge.observedConfigOptions(opened.externalSessionId))
                if (openCatalog.isEmptyCatalog) {
                    throw buildEmptyModelCatalogException(
                        operation = operation,
                        client = clientConfig,
                        externalSessionId = opened.externalSessionId,
                        catalog = openCatalog,
                        attempts = attemptNumber,
                        elapsedMs = currentTotalElapsedMs(),
                    )
                }
            }
            val planned = buildConfigPlan(
                clientConfig = clientConfig,
                configOverrides = configOverrides,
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
                requireActiveModelAtEnd = true,
                useNonCancellableWrite = false,
                attemptNumber = attemptNumber,
                elapsedMs = ::currentTotalElapsedMs,
                onStage = { stage = it },
                beforeWrite = {},
                afterWriteCheck = {},
                onLiveTimeout = { timeout, _ -> throw timeout },
            )
            return ColdAttachWorkResult.Ready(generation, identity, bridge, opened, desiredStaticAppend)
        }

        try {
            val workResult = try {
                if (coldAttachRemaining != null) {
                    withTimeoutOrNull(coldAttachRemaining) { executeColdAttachWork() }
                        ?: translateColdAttachTimeout(cause = null)
                } else {
                    executeColdAttachWork()
                }
            } catch (timeout: TimeoutCancellationException) {
                translateColdAttachTimeout(cause = timeout)
            } catch (cancelled: CancellationException) {
                if (cancelled.isAcpAttachPreemptedCancellation()) {
                    cleanupPlanned = true
                }
                cleanupCause = cancelled
                throw cancelled
            } catch (failure: Throwable) {
                cleanupCause = failure
                val transportOpen = openedBridge?.isOpen ?: (openedTransport?.isOpen ?: false)
                // Stop/parent cancel, handle retirement, disconnect, or generation change take precedence
                // over online catalog/config/RPC rejections.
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
                if (failure is AcpSessionNewRejectedException || failure is AcpInitializeRejectedException) {
                    // Confirmed online initialize / session/new RPC rejections must NOT be rewritten
                    // to AcpEnvironmentOfflineException solely because the peer immediately EOF'd
                    // after sending the JSON-RPC error frame (making !bridge.isOpen or clearing process).
                    if (!sameGen || disconnectedGen) {
                        throw AcpEnvironmentOfflineException(
                            environmentId = clientConfig.environmentId,
                            message = failure.message ?: "ACP bridge disconnected while attaching session.",
                            cause = failure,
                        )
                    }
                    cleanupPlanned = true
                    throw failure
                }
                val processStillCurrent = synchronized(attachmentStateLock) { process === attempt }
                if (!processStillCurrent || !sameGen || disconnectedGen) {
                    throw AcpEnvironmentOfflineException(
                        environmentId = clientConfig.environmentId,
                        message = failure.message ?: "ACP bridge disconnected while attaching session.",
                        cause = failure,
                    )
                }
                if (failure is AcpNonRecoverableAttachException) {
                    if (openedBridge != null && !transportOpen) {
                        throw AcpEnvironmentOfflineException(
                            environmentId = clientConfig.environmentId,
                            message = failure.message ?: "ACP bridge disconnected while attaching session.",
                            cause = failure,
                        )
                    }
                    cleanupPlanned = true
                    throw failure
                }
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

            val ready = when (workResult) {
                is ColdAttachWorkResult.ExternalMissing -> {
                    cleanupPlanned = true
                    cleanupCause = workResult.cause
                    return AcpAttachResult.ExternalMissing(workResult.externalSessionId, workResult.cause)
                }
                is ColdAttachWorkResult.Ready -> workResult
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
            if (isAgy) {
                val (expectedModelTarget, expectedModelSource) = expectedModelForAttach(
                    clientConfig = clientConfig,
                    expectedExternalSessionId = expectedExternalSessionId,
                    configOverrides = configOverrides,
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
                } catch (rejected: AcpNonRecoverableAttachException) {
                    cleanupPlanned = true
                    cleanupCause = rejected
                    throw rejected
                }
            }
            val initialPendingFallbackParts = when (ready.opened.systemPromptDelivery) {
                AcpSystemPromptDelivery.Applied -> emptyList()
                AcpSystemPromptDelivery.Disabled ->
                    if (expectedExternalSessionId == null) listOfNotNull(newSessionHistoryPrompt) else emptyList()
                AcpSystemPromptDelivery.FallbackRequired ->
                    if (expectedExternalSessionId == null) {
                        listOfNotNull(ready.appliedSystemPromptAppend, newSessionHistoryPrompt)
                    } else {
                        listOfNotNull(ready.appliedSystemPromptAppend)
                    }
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
                appliedSystemPromptAppend = ready.appliedSystemPromptAppend,
                delivery = ready.opened.systemPromptDelivery,
                pendingFallbackParts = initialPendingFallbackParts,
                lastDeliveredRuntimeState = null,
            )
            if (envProvider is AcpBridgeDirectory && active.invocationId != null) {
                envProvider.publishAttachment(
                    LiveAcpAttachment(
                        checkNotNull(agentId), active.invocationId, clientConfig.environmentId,
                        ready.generation, active.attachmentGeneration,
                    ),
                )
            }
            val visible = synchronized(attachmentStateLock) {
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
                attempt.attachJob = null
                ready.bridge.observedConfigOptions(active.externalSessionId)?.let { publishConfig(active, it) }
                delivered = true
                sessionConfig.value?.options.orEmpty()
            }
            try {
                cacheOptions(clientConfig, visible)
                currentCoroutineContext().ensureActive()
            } catch (cancelled: CancellationException) {
                closeAttachmentLocked(
                    expectedIdentity = active.identity,
                    expectedProcess = attempt,
                    planned = cancelled.isAcpAttachPreemptedCancellation(),
                )
                throw cancelled
            }
            if (!isAttachmentCurrent(active)) {
                closeAttachmentLocked(expectedIdentity = active.identity, expectedProcess = attempt, planned = false)
                throw AcpEnvironmentOfflineException(
                    clientConfig.environmentId, "ACP bridge disconnected while attaching.", ready.bridge.transportFailure,
                )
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
                    planned = cleanupPlanned,
                    transportAlreadyClosed = true,
                )
                val bridgeToClose = openedBridge
                if (bridgeToClose != null) {
                    bridgeToClose.closeWithCause(cleanupCause)
                    val primary = cleanupCause
                    if (primary != null) {
                        bridgeToClose.transportFailure?.suppressedExceptions?.forEach { cleanup ->
                            primary.addSuppressedIfSafe(cleanup)
                        }
                    }
                } else {
                    closeTransport(openedTransport)
                }
            }
        }
    }

    /**
     * Runs native ACP compaction in place. This deliberately does not close or recreate the
     * attachment: ACP returns an ordinary `end_turn` prompt result even when it emits no text.
     */
    public suspend fun compactNative(externalSessionId: String): AcpV1PromptResult =
        compactNative(externalSessionId, expectedModelTarget = null, rearmStaticSystemPrompt = null)

    internal suspend fun compactNative(
        externalSessionId: String,
        expectedModelTarget: String?,
        rearmStaticSystemPrompt: String? = null,
    ): AcpV1PromptResult {
        val active = mutex.withLock {
            attachment?.takeIf {
                it.externalSessionId == externalSessionId && isAttachmentCurrent(it)
            }
        } ?: throw attachmentInterrupted(externalSessionId)
        val isAgy = isAgyCommand(active.client.command)
        val modelSource = expectedModelTarget?.let { AcpConfigOptionSource.PersistedOverride }
        fun verifyAgyBeforeCompact() {
            if (isAgy) {
                requireAgyActiveModelReady(
                    client = active.client,
                    externalSessionId = externalSessionId,
                    observedOptions = active.bridge.observedConfigOptions(externalSessionId),
                    expectedModelTarget = expectedModelTarget,
                    expectedModelSource = modelSource,
                    operation = "compactNative",
                )
            }
        }
        verifyAgyBeforeCompact()
        val result = try {
            active.bridge.compactNative(externalSessionId) { verifyAgyBeforeCompact() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: AcpNonRecoverableAttachException) {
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
        if (result.stopReason == "end_turn") {
            synchronized(attachmentStateLock) {
                if (attachment === active) {
                    active.lastDeliveredRuntimeState = null
                    if (active.delivery == AcpSystemPromptDelivery.FallbackRequired) {
                        val staticCore = rearmStaticSystemPrompt ?: active.appliedSystemPromptAppend
                        if (staticCore != null && staticCore !in active.pendingFallbackParts) {
                            active.pendingFallbackParts = listOf(staticCore) + active.pendingFallbackParts
                        }
                    }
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
        beforeWireSend: () -> Unit = {},
        onSendEntered: () -> Unit = {},
        onUpdate: (suspend (AcpV1SessionUpdate) -> Unit)? = null,
        onQuarantineRequired: suspend () -> Unit = {},
        canSendStopCancel: suspend () -> Boolean = { true },
        attempt: AcpPromptAttempt? = null,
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
                beforeWireSend = beforeWireSend,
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
                val invocation = synchronized(attachmentStateLock) {
                    requireCurrentAttachment()
                    active.invocationId
                }
                if (attempt != null) {
                    withContext(NonCancellable) {
                        attempt.opened = attempt.host.openAcpPromptScope(
                            checkNotNull(invocation), active.attachmentGeneration, attempt.epoch,
                        )
                    }
                    if (attempt.opened == null) return@promptFenced false
                    currentCoroutineContext().ensureActive()
                }
                fun currentRequest() = synchronized(attachmentStateLock) {
                    !retired && process === expectedProcess && active.activePromptGate === gate &&
                        !gate.isSealed() && isAttachmentCurrent(active)
                }
                suspend fun evaluatePreemption(): Boolean {
                    if (!currentRequest()) return false
                    if (attempt == null) return canPreempt()
                    val decision = attempt.host.evaluateAcpPreemption(checkNotNull(attempt.opened), attempt.winner)
                    if (!currentRequest()) return false
                    return when (decision) {
                        is AcpPreemptDecision.AcpAwaitWon -> {
                            attempt.winner = decision.awaitId to decision.commandId
                            true
                        }
                        AcpPreemptDecision.NormalPreempt -> true
                        AcpPreemptDecision.None -> false
                    }
                }
                suspend fun checkPreemption(): Boolean? = try {
                    evaluatePreemption()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (attempt?.opened != null && gate.tryFailOrTimeout(failure) {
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
                            val valid = checkPreemption() ?: break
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

                            val remainingBudget = (firstWinMs + CancelTotalBudgetMs) - monotonicTimeMs()
                            if (remainingBudget <= 0L) break
                            val writeTimeoutMs = minOf(CancelWriteTimeoutMs, remainingBudget)

                            val enteredN = gate.tryEnterCancelWrite {
                                attachment === active &&
                                    active.identity === expectedIdentity &&
                                    active.bridge.isOpen
                            } ?: break

                            lastWriteMs = monotonicTimeMs()
                            if (attempt?.winner != null) attempt.cancelWriteAttempted = true
                            var writeSucceeded = false
                            try {
                                withTimeout(writeTimeoutMs) {
                                    active.bridge.sendCancelLineRaw(externalSessionId)
                                }
                                writeSucceeded = true
                            } catch (failure: Throwable) {
                                if (failure !is CancellationException || failure is TimeoutCancellationException) {
                                    attempt?.cancelFailed = true
                                }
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
                    // Partial/unknown write unless AcpPromptNotAttemptedException or pre-send rejection proved zero bytes sent.
                    if (failure !is AcpPromptNotAttemptedException && failure !is AcpNonRecoverableAttachException) {
                        active.bridge.closeWithCause(failure)
                        closeAttachmentLocked(
                            expectedIdentity = expectedIdentity,
                            expectedProcess = expectedProcess,
                            transportAlreadyClosed = true,
                        )
                    }
                    if (failure is CancellationException ||
                        failure is AcpPromptNotAttemptedException ||
                        failure is AcpNonRecoverableAttachException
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
        if (isAgyCommand(client.command)) {
            val liveCatalog = inspectAgyModelCatalog(active.bridge.observedConfigOptions(active.externalSessionId))
            if (liveCatalog.isEmptyCatalog) {
                closeAttachmentLocked(expectedIdentity = active.identity, planned = true)
                throw buildEmptyModelCatalogException(
                    operation = "reconcileLiveConfigOptions",
                    client = client,
                    externalSessionId = active.externalSessionId,
                    catalog = liveCatalog,
                    attempts = 1,
                    elapsedMs = 0L,
                )
            }
        }
        reconcileConfigOverrides(
            active = active,
            overrides = overrides,
            requireActiveModelAtEnd = false,
            operation = "reconcileLiveConfigOptions",
            beforeWrite = beforeWrite,
        )
    }

    private suspend fun reconcileConfigOverrides(
        active: LiveAttachment,
        overrides: Map<String, String>,
        requireActiveModelAtEnd: Boolean,
        operation: String,
        beforeWrite: suspend () -> Unit,
    ): List<AcpConfigOption> {
        val isAgy = isAgyCommand(active.client.command)
        val planned = buildConfigPlan(
            clientConfig = active.client,
            configOverrides = overrides,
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
                useNonCancellableWrite = true,
                attemptNumber = 1,
                elapsedMs = { 0L },
                onStage = {},
                beforeWrite = beforeWrite,
                afterWriteCheck = ::requireCurrent,
                onLiveTimeout = { timeout, stage ->
                    val stillOnline = isAttachmentCurrent(active)
                    closeAttachmentLocked(
                        expectedIdentity = active.identity,
                        planned = stillOnline,
                        transportAlreadyClosed = true,
                    )
                    active.bridge.closeWithCause(timeout)
                    if (stillOnline) {
                        throw buildColdAttachTimeoutException(
                            operation = operation,
                            stage = stage,
                            client = active.client,
                            attempts = 1,
                            elapsedMs = 0L,
                            budgetMs = null,
                            cause = timeout,
                        )
                    }
                    throw attachmentInterrupted(active.externalSessionId, timeout)
                },
            )
            return sessionConfig.value?.options.orEmpty().also {
                if (wroteOption) cacheOptions(active.client, it)
            }
        } catch (failure: Exception) {
            if (failure is CancellationException || failure is RecoverableTurnInterruptionException) throw failure
            if (failure is AcpColdAttachTimeoutException) throw failure
            if (failure is AcpNonRecoverableAttachException) {
                if (!isAttachmentCurrent(active)) {
                    throw attachmentInterrupted(active.externalSessionId, failure)
                }
                if (failure is AcpEmptyModelCatalogException) {
                    closeAttachmentLocked(expectedIdentity = active.identity, planned = true)
                }
                throw failure
            }
            if (!isAttachmentCurrent(active) || isDisconnectError(failure)) {
                throw attachmentInterrupted(active.externalSessionId, failure)
            }
            throw failure
        }
    }

    private fun buildConfigPlan(
        clientConfig: AcpClientConfig,
        configOverrides: Map<String, String>,
        includeDefaults: Boolean,
        includeAgyFixedMode: Boolean,
        isAgy: Boolean,
    ): List<PlannedConfigOption> = buildList {
        if (includeDefaults) {
            for ((cfgId, value) in clientConfig.defaults) {
                if (cfgId in configOverrides) continue
                if (isAgy && cfgId == "mode") continue
                add(PlannedConfigOption(cfgId, value, AcpConfigOptionSource.RuntimeDefault))
            }
        }
        for ((cfgId, value) in configOverrides) {
            if (isAgy && cfgId == "mode") continue
            add(PlannedConfigOption(cfgId, value, AcpConfigOptionSource.PersistedOverride))
        }
        if (isAgy && includeAgyFixedMode) {
            add(PlannedConfigOption("mode", "accept-edits", AcpConfigOptionSource.AgyFixedMode))
        }
    }

    private fun expectedModelForAttach(
        clientConfig: AcpClientConfig,
        expectedExternalSessionId: String?,
        configOverrides: Map<String, String>,
    ): Pair<String?, AcpConfigOptionSource?> {
        if ("model" in configOverrides) {
            return configOverrides["model"] to AcpConfigOptionSource.PersistedOverride
        }
        if (expectedExternalSessionId == null && "model" in clientConfig.defaults) {
            return clientConfig.defaults["model"] to AcpConfigOptionSource.RuntimeDefault
        }
        return null to null
    }

    private suspend fun applyConfigPlan(
        client: AcpClientConfig,
        bridge: AcpV1Bridge,
        externalSessionId: String,
        operation: String,
        entries: List<PlannedConfigOption>,
        isAgy: Boolean,
        requireActiveModelAtEnd: Boolean,
        useNonCancellableWrite: Boolean,
        attemptNumber: Int,
        elapsedMs: () -> Long,
        onStage: (String) -> Unit,
        beforeWrite: suspend () -> Unit,
        afterWriteCheck: () -> Unit,
        onLiveTimeout: (TimeoutCancellationException, String) -> Nothing,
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

            if (isAgy && cfgId != "mode") {
                val currentObservedOptions = bridge.observedConfigOptions(externalSessionId)
                val optionMeta = currentObservedOptions?.lastOrNull { it.id == cfgId }
                val availableChoices = optionMeta?.validChoiceValues().orEmpty()
                val observedValue = bridge.knownConfigOptionValue(externalSessionId, cfgId)

                if (targetValue.isBlank()) {
                    if (cfgId == "model" || source == AcpConfigOptionSource.PersistedOverride) {
                        val detail = if (cfgId == "model" && source == AcpConfigOptionSource.RuntimeDefault) {
                            "ACP client default model is blank; update the client default model."
                        } else {
                            "Target value for ACP config option '$cfgId' must not be blank."
                        }
                        throw buildConfigOptionRejectedException(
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

                val mustBeInCatalog = cfgId == "model" || availableChoices.isNotEmpty()
                if (mustBeInCatalog && targetValue !in availableChoices) {
                    if (cfgId == "model" || source == AcpConfigOptionSource.PersistedOverride) {
                        val detail = if (cfgId == "model" && source == AcpConfigOptionSource.RuntimeDefault) {
                            "ACP client default model '$targetValue' is not available on this bridge; update the client default model."
                        } else {
                            "Target value '$targetValue' for ACP config option '$cfgId' is not in this bridge's available choices."
                        }
                        throw buildConfigOptionRejectedException(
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

            val writeOutcome = try {
                if (useNonCancellableWrite) {
                    withContext(NonCancellable) { bridge.setConfigOptionDetailed(externalSessionId, cfgId, targetValue) }
                } else {
                    bridge.setConfigOptionDetailed(externalSessionId, cfgId, targetValue)
                }
            } catch (timeout: TimeoutCancellationException) {
                if (useNonCancellableWrite) {
                    onLiveTimeout(timeout, stageName)
                } else {
                    throw timeout
                }
            } catch (rpcEx: AcpRpcException) {
                val latestOptions = bridge.observedConfigOptions(externalSessionId)
                val latestChoices = latestOptions?.lastOrNull { it.id == cfgId }?.validChoiceValues().orEmpty()
                val latestObserved = bridge.knownConfigOptionValue(externalSessionId, cfgId)

                if (isAgy && cfgId == "model") {
                    val latestCatalog = inspectAgyModelCatalog(latestOptions)
                    if (latestCatalog.isEmptyCatalog && isAgyModelParamRejection(rpcEx)) {
                        throw buildEmptyModelCatalogException(
                            operation = operation,
                            client = client,
                            externalSessionId = externalSessionId,
                            catalog = latestCatalog,
                            attempts = attemptNumber,
                            elapsedMs = elapsedMs(),
                            rpcCause = rpcEx,
                        )
                    }
                }

                val mustFail = when (source) {
                    AcpConfigOptionSource.PersistedOverride -> true
                    AcpConfigOptionSource.RuntimeDefault -> isAgy && cfgId == "model"
                    AcpConfigOptionSource.AgyFixedMode -> false
                }
                if (mustFail) {
                    val detail = if (isAgy && cfgId == "model" && source == AcpConfigOptionSource.RuntimeDefault) {
                        "ACP client default model '$targetValue' was rejected; update the client default model."
                    } else {
                        "ACP session rejected config option '$cfgId'."
                    }
                    throw buildConfigOptionRejectedException(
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

            afterWriteCheck()
            wroteOption = true

            val freshObserved = writeOutcome.freshObservedValue
            if (freshObserved != null && freshObserved != targetValue) {
                val latestOptions = bridge.observedConfigOptions(externalSessionId)
                val latestChoices = latestOptions?.lastOrNull { it.id == cfgId }?.validChoiceValues().orEmpty()
                val mustFail = when (source) {
                    AcpConfigOptionSource.PersistedOverride -> true
                    AcpConfigOptionSource.RuntimeDefault -> isAgy && cfgId == "model"
                    AcpConfigOptionSource.AgyFixedMode -> false
                }
                if (mustFail) {
                    val detail = if (isAgy && cfgId == "model" && source == AcpConfigOptionSource.RuntimeDefault) {
                        "ACP client default model '$targetValue' was not applied (observed '$freshObserved'); update the client default model."
                    } else {
                        "ACP session did not apply config option '$cfgId': expected '$targetValue', observed '$freshObserved'."
                    }
                    throw buildConfigOptionRejectedException(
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
        if (isAgyCommand(client.command) && inspectAgyModelCatalog(options).isEmptyCatalog) return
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
            LiveAcpAttachment(checkNotNull(agentId), invocationId, envId, generation, current.attachmentGeneration)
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
            if (failure is AcpCancelTimeoutException || failure is AcpNonRecoverableAttachException) return false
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
