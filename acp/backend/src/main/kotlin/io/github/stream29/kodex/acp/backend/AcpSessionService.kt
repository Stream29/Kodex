@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.backend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpActiveToolCall
import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpAskUserSource
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitPage
import io.github.stream29.kodex.acp.contract.AcpCommitRecord
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpDetachReason
import io.github.stream29.kodex.acp.contract.AcpEnvironmentCommandRouter
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.acp.contract.AcpReadPage
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpReadView
import io.github.stream29.kodex.acp.contract.AcpRunningPhase
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionStreamEvent
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.acp.contract.AcpStopEvent
import io.github.stream29.kodex.acp.contract.AcpSubmitReceipt
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.acp.contract.QueuedAcpPrompt
import io.github.stream29.kodex.acp.contract.isAcpSubmitCommandId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.nio.ByteBuffer
import kotlin.time.Clock

private val AcpServiceLogger = KotlinLogging.logger {}
private const val TurnLeaseTtlMs = 15_000L
private const val TurnLeaseRenewIntervalMs = 5_000L
private const val BridgeCancelWriteTimeoutMs = 3_000L
private const val BridgePromptWriteTimeoutMs = 20_000L
private const val ContinuationPrompt = "Connection was briefly interrupted; please continue your previous task."
private const val DeliveryUnknownMessage = "Prompt delivery outcome is unknown; check session history before retrying."
private const val ControlCommandIdField = "control_command_id"
private const val ControlTurnIdField = "control_turn_id"
private const val UserStopPayload = """{"reason":"user_stop"}"""
private val ActiveToolStatuses = setOf("pending", "in_progress", "running")
private const val MaxNormalizedAskCallsPerSession = 256
private class AcpTurnLeaseLost : IllegalStateException("ACP turn lease expired.")

/** Environment lookup and transport factory injected by Cloud Backend's `EnvironmentConnectionHub`. */
public interface AcpEnvironmentBridgeProvider {
    public fun listAcpEnvironments(): List<AcpEnvironmentDescriptor>
    public fun resolveEnvironmentByName(name: String): AcpEnvironmentDescriptor?
    public fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor?
    public suspend fun openTransport(
        environmentId: String,
        command: String,
        args: List<String>,
        sessionId: AcpSessionId? = null,
    ): Pair<Long, AcpTransport>
}

public data class AcpEnvironmentDescriptor(
    public val environmentId: String,
    public val displayName: String,
    public val online: Boolean,
    public val agyAcp: Boolean,
    public val generation: Long? = null,
)

/**
 * Core parallel ACP Session orchestrator implementing all closed mathematical invariants:
 * - Kodex-originated only (PG `acp_sessions` + `acp_session_commits` is sole durable truth)
 * - PG-first writes before Redis `:state` + `:pub`
 * - Detach preserves unsent controls; explicit stop/delete clears them
 * - A durable pending ask pauses ordinary queued prompts; structured answers can resume independently
 * - Level-triggered `:waiters` wakeup callback + Notification Hook callback
 * - One bridge per attached session, closed by the local idle TTL reaper
 */
public class AcpSessionService(
    scope: CoroutineScope,
    private val store: AcpStore,
    private val hotState: AcpHotStateBacking,
    private val envProvider: AcpEnvironmentBridgeProvider,
    private val idleDetachTimeoutMs: Long = 300_000L,
    private val watchdogIntervalMs: Long = 3_000L,
    private val enableWatchdog: Boolean = true,
    injectKodexSystemPrompt: Boolean = true,
    private val onStopEvent: suspend (AcpStopEvent, Set<Int>) -> Unit = { _, _ -> },
    private val onDeleteSession: suspend (AcpSessionId) -> Unit = {},
    private val onAskCreated: suspend (AcpSessionId, AcpAskUserEntry, String?) -> Unit = { _, _, _ -> },
    watchdogBackoffMs: List<Long> = listOf(5_000L, 15_000L, 30_000L, 60_000L),
    private val reconnectSettleMs: Long = 4_000L,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : AcpEnvironmentCommandRouter, AutoCloseable {
    private val scope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val systemPromptAppend = if (injectKodexSystemPrompt) renderAcpSystemPromptAppend() else null

    private class EnvGateway(
        val environmentId: String,
        val generation: Long,
        val bridgeId: String,
        val bridge: AcpV1Bridge,
    ) {
        @Volatile var externalSessionId: String? = null
    }

    private val gateways = ConcurrentHashMap<AcpSessionId, EnvGateway>()

    private val sessionMutexes = ConcurrentHashMap<AcpSessionId, Mutex>()
    private val attachWaiters = ConcurrentHashMap<AcpSessionId, CompletableDeferred<Unit>>()
    private val activeTurnJobs = ConcurrentHashMap<AcpSessionId, Job>()
    private val idleReapJobs = ConcurrentHashMap<AcpSessionId, Job>()
    private val catalogNonce = MutableStateFlow(1L)
    private val recovering = ConcurrentHashMap.newKeySet<AcpSessionId>()
    private val prewarming = ConcurrentHashMap.newKeySet<AcpSessionId>()
    private val recoveryFailures = ConcurrentHashMap<AcpSessionId, Int>()
    private val watchdogBackoffMs = watchdogBackoffMs.toList()
    private val reconnectNotBefore = ConcurrentHashMap<String, Long>()
    private val askWaiters = ConcurrentHashMap<AcpSessionId, MutableMap<Int, MutableSet<CompletableDeferred<AcpAskUserAnswer>>>>()
    // Under the session mutex; a provider can finish an ask call in a later turn.
    private val normalizedAskCalls = ConcurrentHashMap<AcpSessionId, LinkedHashSet<String>>()

    // Per-turn streaming accumulator (kept in memory during Running, flushed PG-first on block/turn end)
    private class ActiveTurnBuffer(
        val turnId: String,
        val thoughtBuf: StringBuilder = StringBuilder(),
        val messageBuf: StringBuilder = StringBuilder(),
        var activeTextKey: String? = null,
        var activeThoughtKey: String? = null,
        val toolCalls: LinkedHashMap<String, JsonObject> = linkedMapOf(),
        var latestUsage: AcpContextUsage? = null,
        var lastAssistantText: String? = null,
        val control: AcpControlEnvelope? = null,
        val answerAskId: Int? = null,
        val userPayload: String = "",
        var promptWritten: Boolean = false,
        var deliveryUnknown: Boolean = false,
        var stopRequested: Boolean = false,
        var replacementRequested: Boolean = false,
        var awaitingResponse: (() -> Boolean)? = null,
        var cancelGranted: Boolean = false,
        var textCleanupFailed: Boolean = false,
        var userStop: Boolean = false,
    )

    private val activeBuffers = ConcurrentHashMap<AcpSessionId, ActiveTurnBuffer>()
    init {
        require(this.watchdogBackoffMs.isNotEmpty() && this.watchdogBackoffMs.all { it > 0L })
        require(reconnectSettleMs >= 0L)
        if (enableWatchdog) {
            require(watchdogIntervalMs > 0L)
            this.scope.launch(CoroutineName("AcpTurnWatchdog")) {
                while (isActive) {
                    try {
                        for (stored in store.listSessions(includeArchived = false)) {
                            val sid = stored.sessionId
                            sessionMutex(sid).withLock {
                                val current = store.getSession(sid) ?: return@withLock
                                if (needsWatchdogLocked(current)) registerWatchdog(current)
                            }
                        }
                        break
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        AcpServiceLogger.warn(failure) { "ACP watchdog startup scan failed; retrying." }
                        delay(this@AcpSessionService.watchdogBackoffMs.first())
                    }
                }
                while (isActive) {
                    delay(watchdogIntervalMs)
                    sweepSafely()
                }
            }
        }
    }

    private fun sessionMutex(sid: AcpSessionId): Mutex =
        sessionMutexes.computeIfAbsent(sid) { Mutex() }

    private fun catalogChanged() = catalogNonce.update { it + 1L }

    private suspend fun commitState(sessionId: AcpSessionId, snapshot: AcpHotSnapshot) {
        hotState.commitState(sessionId, snapshot)
        catalogChanged()
    }

    public fun streamCatalogNonce(): Flow<Long> = catalogNonce.asStateFlow()
    public fun followActiveText(textKey: String): Flow<String> = hotState.followActiveText(textKey)
    public fun observeHotStateChanges(sessionId: AcpSessionId): Flow<AcpHotSnapshot?> =
        hotState.observeChanges(sessionId)

    // --- Environments & Configs ---

    public fun listEnvironments(): List<AcpEnvironmentSummary> =
        envProvider.listAcpEnvironments().map { AcpEnvironmentSummary(it.displayName, it.online) }

    public suspend fun listClientConfigs(): List<AcpClientConfig> {
        val environments = envProvider.listAcpEnvironments().associateBy { it.environmentId }
        return store.listClientConfigs().map { it.withEnvironment(environments[it.environmentId]) }
    }

    public suspend fun upsertClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig {
        require(name.isNotBlank() && command.isNotBlank()) { "ACP client name and command must not be blank." }
        require('\u0000' !in command && args.none { '\u0000' in it }) { "ACP command and args must not contain NUL." }
        val env = envProvider.resolveEnvironmentById(environmentId)
            ?: throw IllegalArgumentException("Unknown environment '$environmentId'.")
        return store.upsertClientConfig(id, name.trim(), environmentId, command, args, defaults).withEnvironment(env)
            .also { catalogChanged() }
    }

    public suspend fun deleteClientConfig(id: String): Boolean = store.deleteClientConfig(id).also { if (it) catalogChanged() }

    public suspend fun probeClientConfigOptions(id: String, cwd: String? = null): AcpClientConfig {
        require(cwd == null || cwd.isNotBlank()) { "ACP probe cwd must not be blank." }
        val config = requireClientConfig(id)
        check(envProvider.resolveEnvironmentById(config.environmentId)?.online == true) { "ACP client environment is offline." }
        // Keep discovery traffic independent of real sessions and always tear down the probe process,
        // including when a client does not implement session/close.
        val rawOptions = withTimeoutOrNull(25_000) {
            val (_, transport) = envProvider.openTransport(config.environmentId, config.command, config.args)
            AcpV1Bridge(scope, transport).use { bridge ->
                val opened = bridge.newSession(cwd ?: "/tmp")
                bridge.closeSession(opened.externalSessionId, timeoutMs = 2_000)
                opened.configOptions
            }
        } ?: error("ACP client probe timed out.")
        val options = filterVisibleConfigOptions(rawOptions, isAgyCommand(config.command))
        val cached = store.cacheClientConfigOptions(config, options)
            ?: error("ACP client launch settings changed during probing.")
        catalogChanged()
        return cached.withEnvironment(envProvider.resolveEnvironmentById(cached.environmentId))
    }

    private suspend fun requireClientConfig(id: String): AcpClientConfig =
        requireNotNull(store.getClientConfig(id)) { "ACP client profile '$id' was not found." }

    private fun AcpClientConfig.withEnvironment(env: AcpEnvironmentDescriptor?): AcpClientConfig =
        copy(
            environmentName = env?.displayName.orEmpty(),
            online = env?.online == true,
            cachedConfigOptions = filterVisibleConfigOptions(cachedConfigOptions, isAgyCommand(command)),
        )

    private fun isAgyCommand(command: String): Boolean {
        val base = command.trim().substringAfterLast('/').substringAfterLast('\\').lowercase()
        return base == "agy" || base == "agy.exe"
    }

    private fun filterVisibleConfigOptions(options: List<AcpConfigOption>, isAgy: Boolean): List<AcpConfigOption> =
        if (isAgy) options.filterNot { it.id == "mode" } else options

    // --- Sessions Directory & CRUD ---

    public suspend fun listSessions(
        environmentName: String? = null,
        includeArchived: Boolean = false,
    ): List<AcpSessionSummary> {
        val environments = envProvider.listAcpEnvironments().associateBy { it.environmentId }
        val envId = environmentName?.let { name ->
            environments[name]?.environmentId
                ?: environments.values.singleOrNull { it.displayName == name }?.environmentId
                ?: return emptyList()
        }
        val rows = store.listSessionsWithLatestSeq(envId, includeArchived)
        if (rows.isEmpty()) return emptyList()

        val hot = hotState.readCatalogHotStates(rows.map { it.session.sessionId })
        val tails = buildMap {
            for (batch in rows.asSequence().filter { it.latestSeq >= 0 }.chunked(AcpCatalogTailBatchSize)) {
                putAll(store.deriveTailStatesBatch(batch.associate { it.session.sessionId to it.latestSeq }))
            }
        }
        return rows.map { (session, latestSeq) ->
            val env = environments[session.environmentId]
            val online = env?.online == true
            val view = hot.getValue(session.sessionId)
            val tail = tails[session.sessionId] ?: AcpTailState()
            val hotState = view.snapshot?.state ?: AcpSessionStateValue.Detached()
            val raw = projectDurableStop(session.sessionId, hotState, tail)
            sessionSummary(
                session, env, online, raw, latestSeq, view.queueSize, tail.pendingAsk, view.pendingInputs,
                tail.interrupted,
            )
        }
    }

    /** Reads actual turn state, without applying the individual-session view's offline mask. */
    public suspend fun readCatalogRunning(sessionIds: List<AcpSessionId>): Set<AcpSessionId> =
        hotState.readCatalogHotStates(sessionIds).filterValues {
            // Running includes both the Started and Cancelling phases.
            it.snapshot?.state is AcpSessionStateValue.Running
        }.keys

    /** Reads unanswered asks independently of attachment and reachability. */
    public suspend fun readCatalogPendingAskIds(sessionIds: List<AcpSessionId>): Set<AcpSessionId> =
        readCatalogAsks(sessionIds.associateWith { Int.MAX_VALUE }).keys

    private suspend fun readCatalogAsks(latestSeqBySession: Map<AcpSessionId, Int>): Map<AcpSessionId, AcpAskUserEntry> =
        buildMap {
            latestSeqBySession.entries.asSequence().filter { it.value >= 0 }.chunked(AcpCatalogTailBatchSize).forEach { batch ->
                putAll(store.deriveTailAwaitingAnswerBatch(batch.associate { it.key to it.value }))
            }
        }

    public suspend fun getSessionSummary(sessionId: AcpSessionId): AcpSessionSummary? {
        val stored = store.getSession(sessionId) ?: return null
        return toSummary(stored)
    }

    public suspend fun readEvents(
        sessionId: AcpSessionId,
        afterSeq: Int? = null,
        beforeSeq: Int? = null,
        limit: Int = 100,
        view: AcpReadView = AcpReadView.Full,
    ): AcpReadPage = store.readEvents(sessionId, afterSeq, beforeSeq, limit, view)

    public suspend fun countCommitsIn(
        sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>,
    ): Int {
        requireStoredSession(sessionId)
        return store.countCommitsIn(sessionId, fromInclusive, toInclusive, types)
    }

    public suspend fun queryCommits(
        sessionId: AcpSessionId, fromInclusive: Int, toInclusive: Int, types: Set<AcpCommitType>,
        direction: AcpCommitDirection, limit: Int,
    ): AcpCommitPage {
        requireStoredSession(sessionId)
        return store.queryCommits(sessionId, fromInclusive, toInclusive, types, direction, limit)
    }

    public suspend fun createAcpAskUser(
        sessionId: AcpSessionId, args: AcpAskUserArgs, waitForAnswer: Boolean = false,
    ): AcpAskUserEntry {
        args.validate()
        val (entry, turnId) = sessionMutex(sessionId).withLock {
            requireStoredSession(sessionId)
            val snap = hotState.getSnapshot(sessionId)
            val entry = createAskLocked(sessionId, args, AcpAskUserSource.KodexAsk, waitForAnswer, snap)
            entry to (snap?.state as? AcpSessionStateValue.Running)?.turnId
        }
        publishAskCreated(sessionId, entry, turnId)
        return entry
    }

    public suspend fun submitAcpAskUserAnswer(
        sessionId: AcpSessionId, askId: Int, answers: AcpAskUserAnswer,
    ): AcpAskUserEntry {
        val answered = sessionMutex(sessionId).withLock {
            val stored = requireStoredSession(sessionId)
            val ledger = store.readAskLedger(sessionId, resolveContinuations = true)
            val entry = ledger.requireEntry(askId)
            if (entry.answer != null) throw AcpAskAlreadyAnswered(askId)
            answers.validateFor(entry.arguments)
            val updated = entry.copy(answer = answers)
            val waiters = askWaiters[sessionId]?.get(askId).orEmpty()
            val resumesViaPrompt = entry.source == AcpAskUserSource.AcpNative ||
                (askId !in ledger.waitForAnswer && waiters.none { it.isActive })
            val newLedger = ledger.copy(
                entries = ledger.entries.map { if (it.askId == askId) updated else it },
                waitForAnswer = ledger.waitForAnswer - askId,
                continuations = if (resumesViaPrompt) ledger.continuations + askId else ledger.continuations,
            )
            val snap = hotState.getSnapshot(sessionId)
            if (resumesViaPrompt) registerWatchdog(stored)
            val record = appendAskSnapshot(sessionId, newLedger)
            scope.launch { resumeAfterAnswer(sessionId) }
            waiters.forEach { it.complete(answers) }
            publishAskStateLocked(sessionId, snap, newLedger, record.commitIndex)
            updated
        }
        return answered
    }

    public suspend fun awaitAcpAskUserAnswer(sessionId: AcpSessionId, askId: Int): AcpAskUserAnswer {
        val waiter = sessionMutex(sessionId).withLock {
            requireStoredSession(sessionId)
            val entry = store.readAskLedger(sessionId).requireEntry(askId)
            entry.answer?.let { return it }
            val waiter = CompletableDeferred<AcpAskUserAnswer>(scope.coroutineContext[Job])
            askWaiters.getOrPut(sessionId) { mutableMapOf() }.getOrPut(askId) { mutableSetOf() }.add(waiter)
            waiter
        }
        try {
            return waiter.await()
        } finally {
            waiter.cancel()
            withContext(NonCancellable) {
                sessionMutex(sessionId).withLock {
                    val sessionWaiters = askWaiters[sessionId] ?: return@withLock
                    sessionWaiters[askId]?.let {
                        it.remove(waiter)
                        if (it.isEmpty()) sessionWaiters.remove(askId)
                    }
                    if (sessionWaiters.isEmpty()) askWaiters.remove(sessionId)
                }
            }
        }
    }

    private fun AcpAskLedger.requireEntry(askId: Int): AcpAskUserEntry =
        entries.firstOrNull { it.askId == askId } ?: throw AcpAskNotFound(askId)

    private suspend fun requireStoredSession(sessionId: AcpSessionId): StoredAcpSession =
        store.getSession(sessionId) ?: throw NoSuchElementException("ACP session ${sessionId.value} not found.")

    private suspend fun createAskLocked(
        sid: AcpSessionId, args: AcpAskUserArgs, source: AcpAskUserSource,
        waitForAnswer: Boolean, snap: AcpHotSnapshot?,
    ): AcpAskUserEntry {
        val ledger = store.readAskLedger(sid, resolveContinuations = true)
        val entry = AcpAskUserEntry(
            askId = (ledger.entries.lastOrNull()?.askId ?: 0) + 1,
            arguments = args,
            source = source,
            createdAt = Clock.System.now(),
        )
        val updated = ledger.copy(
            entries = ledger.entries + entry,
            waitForAnswer = if (waitForAnswer) ledger.waitForAnswer + entry.askId else ledger.waitForAnswer,
        )
        val record = appendAskSnapshot(sid, updated)
        publishAskStateLocked(sid, snap, updated, record.commitIndex)
        return entry
    }

    private suspend fun appendAskSnapshot(sid: AcpSessionId, ledger: AcpAskLedger): AcpCommitRecord =
        appendRecord(sid, AcpCommitType.AskUserSnapshot, AcpContractJson.encodeToString(AcpAskLedger.serializer(), ledger))

    private suspend fun publishAskStateLocked(sid: AcpSessionId, snap: AcpHotSnapshot?, ledger: AcpAskLedger, seq: Int) {
        val snapshot = snap ?: AcpHotSnapshot()
        val state = when (val current = snapshot.state) {
            AcpSessionStateValue.Idle, AcpSessionStateValue.AwaitingAnswer -> awaitingOrIdle(ledger.pending)
            AcpSessionStateValue.Stopped -> if (ledger.pending != null) AcpSessionStateValue.AwaitingAnswer else current
            else -> current
        }
        commitState(sid, snapshot.copy(state = state, latestSeq = seq))
    }

    private fun awaitingOrIdle(entry: AcpAskUserEntry?): AcpSessionStateValue =
        if (entry == null) AcpSessionStateValue.Idle else AcpSessionStateValue.AwaitingAnswer

    private suspend fun publishAskCreated(sid: AcpSessionId, entry: AcpAskUserEntry, turnId: String?) {
        try {
            onAskCreated(sid, entry, turnId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AcpServiceLogger.warn(failure) { "Could not notify about ACP ask ${entry.askId} in session ${sid.value}." }
        }
    }

    public suspend fun renameSession(sessionId: AcpSessionId, title: String): AcpSessionSummary = sessionMutex(sessionId).withLock {
        require(title.isNotBlank()) { "Title must not be blank." }
        val updated = store.renameSession(sessionId, title.trim())
            ?: throw NoSuchElementException("ACP session ${sessionId.value} not found.")
        publishCurrentState(sessionId)
        toSummary(updated)
    }

    public suspend fun setArchived(sessionId: AcpSessionId, archived: Boolean): AcpSessionSummary {
        val updated = sessionMutex(sessionId).withLock {
            val updated = store.setArchived(sessionId, archived)
                ?: throw NoSuchElementException("ACP session ${sessionId.value} not found.")
            if (archived) {
                hotState.removeWatchdog(sessionId)
                recoveryFailures.remove(sessionId)
            } else if (enableWatchdog && needsWatchdogLocked(updated)) {
                registerWatchdog(updated)
            }
            updated
        }
        catalogChanged()
        return toSummary(updated)
    }

    /** Deletes PG session + cascade events only (never touches remote files). Rejects while Running. */
    public suspend fun deleteSession(sessionId: AcpSessionId): Boolean = sessionMutex(sessionId).withLock {
        val snap = hotState.getSnapshot(sessionId)
        val currentState = snap?.state
        if (currentState is AcpSessionStateValue.Running || currentState is AcpSessionStateValue.Attaching) {
            throw IllegalStateException("Cannot delete ACP session ${sessionId.value} while Running; stop it first.")
        }
        idleReapJobs.remove(sessionId)?.cancel()
        closeGateway(sessionId)
        hotState.clearControls(sessionId)
        hotState.getInflightControl(sessionId)?.let { hotState.clearInflightControl(sessionId, it.envelope.control.commandId) }
        hotState.removeWatchdog(sessionId)
        recoveryFailures.remove(sessionId)
        if (snap != null) hotState.commitState(sessionId, snap.detached(snap.latestSeq, AcpDetachReason.ExplicitlyClosed))
        store.deleteSession(sessionId).also {
            normalizedAskCalls.remove(sessionId)
            if (it) {
                askWaiters.remove(sessionId)?.values?.flatten()?.forEach { waiter ->
                    waiter.completeExceptionally(NoSuchElementException("ACP session ${sessionId.value} was deleted."))
                }
                catalogChanged()
                withContext(NonCancellable) { onDeleteSession(sessionId) }
            }
        }
    }

    /** Serializes an external reference creation with deletion of its ACP session. */
    public suspend fun <T : Any> withExistingSession(sessionId: AcpSessionId, block: suspend () -> T): T? =
        sessionMutex(sessionId).withLock {
            if (store.getSession(sessionId) == null) null else block()
        }

    public suspend fun detachSession(sessionId: AcpSessionId): Unit = sessionMutex(sessionId).withLock {
        val snap = hotState.getSnapshot(sessionId) ?: return@withLock
        check(snap.state !is AcpSessionStateValue.Running) { "Stop the ACP turn before detaching." }
        idleReapJobs.remove(sessionId)?.cancel()
        closeGateway(sessionId)
        commitState(sessionId, snap.detached(store.latestSeq(sessionId), AcpDetachReason.ExplicitlyClosed))
    }

    // --- Spawn / Submit / Stop / Config (AcpEnvironmentCommandRouter) ---

    override suspend fun spawnSession(
        clientConfigId: String,
        cwd: String,
        configOverrides: Map<String, String>,
        initialParts: List<AcpPromptPart>?,
    ): AcpSessionSummary {
        require(cwd.isNotBlank()) { "ACP working directory must not be blank." }
        val client = requireClientConfig(clientConfigId)
        val targetId = client.environmentId
        val env = envProvider.resolveEnvironmentById(targetId)
            ?: throw IllegalArgumentException("Unknown environment '$targetId'.")
        require(env.online) { "Environment '${env.displayName}' is unavailable for ACP." }

        val isAgy = isAgyCommand(client.command)
        val mergedOverrides = buildMap {
            putAll(client.defaults)
            putAll(configOverrides)
            if (isAgy) put("mode", "accept-edits")
        }
        val sid = store.allocateSessionId()
        val defaultTitle = cwd.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').ifBlank { cwd }
        var registered = false
        val stored = try {
            val gw = openGateway(sid, targetId, client.command, client.args)
            val opened = gw.bridge.newSession(cwd, systemPromptAppend)
            var currentConfig = opened.configOptions
            for ((cfgId, value) in mergedOverrides) {
                try {
                    val updated = gw.bridge.setConfigOption(opened.externalSessionId, cfgId, value)
                    if (updated.isNotEmpty()) currentConfig = updated
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (ex: Exception) {
                    AcpServiceLogger.warn(ex) { "Ignoring unsupported ACP default config $cfgId" }
                }
            }
            val visibleConfig = filterVisibleConfigOptions(currentConfig, isAgy)
            if (store.cacheClientConfigOptions(client, visibleConfig) != null) catalogChanged()
            sessionMutex(sid).withLock {
                withContext(NonCancellable) {
                    check(gw.bridge.isOpen) { "ACP bridge closed before session registration." }
                    val row = store.createSession(
                        externalSessionId = opened.externalSessionId,
                        cwd = cwd,
                        title = defaultTitle,
                        initialConfig = visibleConfig,
                        clientConfig = client,
                        sessionId = sid,
                    )
                    registered = true
                    check(gw.bridge.isOpen) { "ACP bridge closed while registering the session." }
                    gw.externalSessionId = row.externalSessionId
                    commitState(sid, AcpHotSnapshot(AcpSessionStateValue.Idle, -1, targetId, gw.generation, gw.bridgeId))
                    scheduleIdleReap(sid)
                    row
                }
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                closeGateway(sid)
                if (registered) {
                    runCatching { deleteSession(sid) }.onFailure { failure.addSuppressed(it) }
                }
            }
            throw failure
        }

        if (!initialParts.isNullOrEmpty()) {
            submitPrompt(stored.sessionId, initialParts, UUID.randomUUID().toString())
        }
        return toSummary(store.getSession(stored.sessionId) ?: stored)
    }

    override suspend fun submitPrompt(
        sessionId: AcpSessionId,
        parts: List<AcpPromptPart>,
        commandId: String,
    ): AcpSubmitReceipt {
        require(parts.isNotEmpty()) { "Prompt must not be empty." }
        require(isAcpSubmitCommandId(commandId)) { "Invalid ACP submit command ID." }
        val replacementTurnId = sessionMutex(sessionId).withLock {
            val stored = requireStoredSession(sessionId)
            // A short-lived watchdog entry also covers a lost enqueue reply.
            registerWatchdog(stored)
            val duplicate = hotState.enqueueControl(sessionId, AcpControl.Prompt(commandId, parts.toList(), nowMs()))
            if (duplicate) return AcpSubmitReceipt(sessionId, commandId, accepted = true)
            catalogChanged()
            activeBuffers[sessionId]?.turnId
        }
        scope.launch { resumeAfterAnswer(sessionId, replacementTurnId) }
        return AcpSubmitReceipt(sessionId, commandId, accepted = true)
    }

    /** Hands a schedule occurrence to the ACP queue or records a durable failure. False means the target was deleted. */
    public suspend fun deliverSystemEvent(
        sessionId: AcpSessionId,
        receiptKey: String,
        scheduleId: Long,
        description: String,
    ): Boolean {
        var failureEvent: AcpStopEvent.TurnFailed? = null
        val prompt = QueuedAcpPrompt(
            "schedule:$receiptKey",
            listOf(AcpPromptPart.Text("[Scheduled event #$scheduleId]\n$description")),
            System.currentTimeMillis(),
        )
        suspend fun deliverLocked(attachFailure: String? = null): Boolean? {
            val stored = store.getSession(sessionId) ?: return false
            if (hotState.hasScheduleReceipt(sessionId, receiptKey) || store.hasScheduleFailure(sessionId, receiptKey)) return true
            val reason = when {
                !isEnvironmentOnline(stored.environmentId) -> "Target ACP environment is offline."
                attachedGateway(stored) != null -> {
                    registerWatchdog(stored)
                    if (!hotState.enqueueScheduleControl(sessionId, receiptKey, AcpControl.SchedulePrompt(
                            prompt.messageId, receiptKey, scheduleId, prompt.parts, prompt.submittedAtEpochMs,
                        ))) {
                        catalogChanged()
                        // Only Idle drains the queue. A scheduled input is never a direct answer.
                        drainQueuedLocked(stored)
                    }
                    return true
                }
                else -> attachFailure ?: return null
            }
            val record = store.appendScheduleFailure(sessionId, receiptKey, buildJsonObject {
                put("schedule_id", scheduleId)
                put("description", description)
                put("message", reason)
            }.toString())
            if (record != null) {
                failureEvent = AcpStopEvent.TurnFailed(sessionId, prompt.messageId, reason)
                val snap = hotState.getSnapshot(sessionId) ?: AcpHotSnapshot()
                commitState(sessionId, snap.copy(latestSeq = record.commitIndex))
            }
            return true
        }

        val lock = sessionMutex(sessionId)
        val settled = lock.withLock { deliverLocked() } ?: run {
            val stored = store.getSession(sessionId) ?: return false
            try {
                withTimeoutOrNull(20_000L) { attachSession(stored); true }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed attachment is settled below, unless the session was deleted.
            }
            lock.withLock { checkNotNull(deliverLocked(attachFailure = "Target ACP session could not attach.")) }
        }
        failureEvent?.let { publishStop(StoppedTurn(it, emptySet())) }
        return settled
    }

    public suspend fun clearSystemEventReceipt(sessionId: AcpSessionId, receiptKey: String) {
        hotState.clearScheduleReceipt(sessionId, receiptKey)
    }

    override suspend fun stopSession(sessionId: AcpSessionId): AcpSessionStateValue = withContext(NonCancellable) {
        var stopped: StoppedTurn? = null
        val parked = sessionMutex(sessionId).withLock {
            val stored = requireStoredSession(sessionId)
            val snap = hotState.getSnapshot(sessionId)
            val running = snap?.state as? AcpSessionStateValue.Running
            val buffer = activeBuffers[sessionId]?.takeIf { it.turnId == running?.turnId }
            val gw = attachedGateway(stored)
            val hadControls = hotState.clearControls(sessionId) > 0
            hotState.removeWatchdog(sessionId)
            recoveryFailures.remove(sessionId)
            settleInflightLocked(sessionId)
            val tail = store.deriveTailState(sessionId)
            val parked = if (tail.pendingAsk != null) AcpSessionStateValue.AwaitingAnswer else AcpSessionStateValue.Stopped
            if (buffer != null) flushText(sessionId, buffer)
            // Make Stop durable before asking the peer to cancel. A crash during cancellation must not reopen it.
            val seq = if (parked == AcpSessionStateValue.Stopped && (!tail.stopped || hadControls))
                appendRecord(sessionId, AcpCommitType.Stopped, UserStopPayload).commitIndex
            else store.latestSeq(sessionId)
            if (buffer != null) {
                buffer.stopRequested = true
                buffer.userStop = parked == AcpSessionStateValue.Stopped
            }
            if (running != null && buffer != null && gw != null) {
                requestTurnCancelLocked(stored, checkNotNull(snap).copy(latestSeq = seq), gw, buffer)
            }
            // The peer may never return a cancellation response. Retire that bridge before parking.
            val keepBridge = parked == AcpSessionStateValue.AwaitingAnswer && running == null &&
                snap?.state != AcpSessionStateValue.Attaching && gw != null
            if (!keepBridge) closeGateway(sessionId)
            idleReapJobs.remove(sessionId)?.cancel()
            if (keepBridge) scheduleIdleReap(sessionId)
            commitState(sessionId, (snap ?: AcpHotSnapshot()).copy(
                state = parked, latestSeq = seq, bridgeId = gw?.bridgeId.takeIf { keepBridge },
            ))
            if (running != null) {
                activeTurnJobs.remove(sessionId)?.cancel(CancellationException("Session stopped by user"))
                if (buffer != null) activeBuffers.remove(sessionId, buffer)
                clearTextKeys(running.activeThoughtKey, running.activeTextKey)
                hotState.releaseTurnLease(sessionId, running.turnId)
                val event = tail.pendingAsk?.let { AcpStopEvent.AwaitingAnswer(sessionId, running.turnId, it) }
                    ?: AcpStopEvent.TurnCancelled(sessionId, running.turnId)
                stopped = StoppedTurn(event, hotState.drainWaiters(sessionId))
            }
            parked
        }
        stopped?.let { publishStop(it) }
        parked
    }

    private suspend fun requestTurnCancelLocked(
        stored: StoredAcpSession,
        snap: AcpHotSnapshot,
        gw: EnvGateway,
        buffer: ActiveTurnBuffer,
    ) {
        val sid = stored.sessionId
        val running = snap.state as AcpSessionStateValue.Running
        val awaiting = buffer.awaitingResponse
        if (awaiting?.invoke() == false) return // The terminal RPC response won.
        commitState(sid, snap.copy(state = running.copy(phase = AcpRunningPhase.Cancelling)))
        if (!buffer.cancelGranted && awaiting?.invoke() == true && gatewayIsCurrent(stored, gw)) {
            buffer.cancelGranted = true
            try {
                val sent = withTimeoutOrNull(BridgeCancelWriteTimeoutMs) {
                    gw.bridge.cancel(stored.externalSessionId)
                    true
                }
                if (sent != true) closeGateway(sid, gw.bridgeId)
            } catch (cancelled: CancellationException) {
                closeGateway(sid, gw.bridgeId)
                throw cancelled
            } catch (failure: Exception) {
                AcpServiceLogger.debug(failure) { "Could not write ACP cancel for session ${sid.value}." }
                // A partially written notification poisons this bridge.
                closeGateway(sid, gw.bridgeId)
            }
        }
    }

    public suspend fun keepSessionAlive(sessionId: AcpSessionId) {
        val stored = store.getSession(sessionId)
            ?: throw NoSuchElementException("ACP session ${sessionId.value} not found.")
        val online = isEnvironmentOnline(stored.environmentId)
        if (!online) return
        val shouldPrewarm = sessionMutex(sessionId).withLock {
            if (store.getSession(sessionId) == null) {
                throw NoSuchElementException("ACP session ${sessionId.value} not found.")
            }
            val snap = hotState.getSnapshot(sessionId)
            val state = snap?.state ?: AcpSessionStateValue.Detached(AcpDetachReason.NeverAttached)
            when (state) {
                is AcpSessionStateValue.Running, AcpSessionStateValue.Attaching, AcpSessionStateValue.Stopped -> false
                AcpSessionStateValue.Idle, AcpSessionStateValue.AwaitingAnswer -> {
                    if (attachedGateway(stored) != null) {
                        scheduleIdleReap(sessionId)
                        false
                    } else {
                        !attachWaiters.containsKey(sessionId)
                    }
                }
                is AcpSessionStateValue.Detached -> {
                    state.reason != AcpDetachReason.ExternalMissing && !attachWaiters.containsKey(sessionId)
                }
            }
        }
        if (shouldPrewarm && prewarming.add(sessionId)) {
            scope.launch(CoroutineName("AcpSessionPrewarm-${sessionId.value}")) {
                try {
                    attachSession(stored)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AcpServiceLogger.debug(failure) { "Background ACP prewarm failed for session ${sessionId.value}." }
                } finally {
                    prewarming.remove(sessionId)
                }
            }
        }
    }

    override suspend fun setConfigOption(
        sessionId: AcpSessionId,
        configId: String,
        value: String,
    ): List<AcpConfigOption> {
        val stored = store.getSession(sessionId)
            ?: throw NoSuchElementException("ACP session ${sessionId.value} not found.")
        val isAgy = isAgyCommand(stored.clientCommand)
        require(!(isAgy && configId == "mode")) { "Mode is fixed to accept-edits for agy sessions." }
        if (attachedGateway(stored) == null || resolveEffectiveState(sessionId) == AcpSessionStateValue.Attaching) {
            attachSession(stored)
        }
        val gw = attachedGateway(stored) ?: error("ACP session is not attached.")
        val updated = filterVisibleConfigOptions(gw.bridge.setConfigOption(stored.externalSessionId, configId, value), isAgy)
        if (updated.isNotEmpty()) {
            sessionMutex(sessionId).withLock {
                if (store.updateSessionSnapshots(sessionId, lastConfig = updated) != null) publishCurrentState(sessionId)
            }
        }
        return updated
    }

    // --- Level-triggered `await_event` registration ---

    /**
     * Registers [agentId] as waiting for [sessionId] to leave `expectedTurnId`.
     * Returns `true` immediately if the level-triggered condition is ALREADY satisfied.
     */
    public suspend fun registerAwaitOrCheckReady(
        sessionId: AcpSessionId,
        expectedTurnId: String,
        agentId: Int,
    ): Boolean = sessionMutex(sessionId).withLock {
        val state = resolveEffectiveState(sessionId)
        val stillSameTurn = state is AcpSessionStateValue.Running && state.turnId == expectedTurnId
        if (stillSameTurn) hotState.addWaiter(sessionId, agentId)
        !stillSameTurn
    }

    // --- SSE Stream ---

    public fun streamSession(sessionId: AcpSessionId): Flow<AcpSessionStreamEvent> = flow {
        var first = true
        hotState.observeChanges(sessionId).conflate().collect {
            val stored = store.getSession(sessionId) ?: return@collect
            val summary = toSummary(stored)
            if (first) {
                first = false
                emit(AcpSessionStreamEvent.Snapshot(summary))
            } else {
                emit(
                    AcpSessionStreamEvent.StateChanged(
                        state = summary.state,
                        online = summary.online,
                        latestSeq = summary.latestSeq,
                        pendingInputCount = summary.pendingInputCount,
                        configOptions = summary.configOptions,
                        usage = summary.usage,
                        title = summary.title,
                        pendingAsk = summary.pendingAsk,
                        pendingInputs = summary.pendingInputs,
                    ),
                )
            }
        }
    }

    // --- WSS Disconnect Notification from EnvironmentConnectionHub ---

    public fun onEnvironmentConnected(environmentId: String) {
        catalogChanged()
        if (!enableWatchdog) return
        val due = nowMs() + reconnectSettleMs
        reconnectNotBefore[environmentId] = due
        scope.launch {
            try {
                for (stored in store.listSessions(environmentId = environmentId, includeArchived = false)) {
                    val sid = stored.sessionId
                    sessionMutex(sid).withLock {
                        if (reconnectNotBefore[environmentId] != due) return@launch
                        val current = store.getSession(sid) ?: return@withLock
                        recoveryFailures.remove(sid)
                        if (needsWatchdogLocked(current)) {
                            hotState.scheduleWatchdog(sid, due)
                            AcpServiceLogger.debug { "ACP watchdog reset for session ${sid.value}; reconnect settles in ${reconnectSettleMs}ms." }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AcpServiceLogger.warn(failure) { "Could not reset ACP watchdog after reconnect to $environmentId." }
            }
        }
    }

    public suspend fun onEnvironmentDisconnected(environmentId: String, generation: Long, bridgeId: String? = null) {
        for ((sid, gw) in gateways) {
            if (gw.environmentId == environmentId && gw.generation == generation &&
                (bridgeId == null || gw.bridgeId == bridgeId) && gateways.remove(sid, gw)
            ) {
                gw.bridge.close()
            }
        }

        catalogChanged()
        for (stored in store.listSessions(environmentId = environmentId, includeArchived = true)) {
            val sid = stored.sessionId
            var stopped: StoppedTurn? = null
            sessionMutex(sid).withLock {
                val snap = hotState.getSnapshot(sid) ?: return@withLock
                if (snap.generation != generation || snap.bridgeId == null ||
                    (bridgeId != null && snap.bridgeId != bridgeId) || store.getSession(sid) == null
                ) return@withLock
                idleReapJobs.remove(sid)?.cancel()
                val running = snap.state as? AcpSessionStateValue.Running
                if (running != null) {
                    activeTurnJobs[sid]?.cancel(CancellationException("Environment disconnected"))
                    val buffer = activeBuffers[sid]?.takeIf { it.turnId == running.turnId }
                    if (buffer != null) flushText(sid, buffer)
                    stopped = clearZombieLocked(
                        stored, snap, running, "Environment disconnected",
                    )
                } else {
                    commitState(sid, snap.detached(store.latestSeq(sid)))
                }
            }
            stopped?.let { publishStop(it) }
        }
    }

    override fun close() {
        scope.cancel()
        gateways.values.forEach { it.bridge.close() }
        gateways.clear()
    }

    // --- Internal Helpers ---

    private suspend fun attachSession(stored: StoredAcpSession, drainQueue: Boolean = true) {
        val sid = stored.sessionId
        val env = envProvider.resolveEnvironmentById(stored.environmentId)
        if (env?.online != true) {
            throw IllegalStateException("Environment is offline.")
        }
        val waiter = CompletableDeferred<Unit>()
        lateinit var gw: EnvGateway
        val existing = sessionMutex(sid).withLock {
            check(store.getSession(sid) != null) { "ACP session was deleted." }
            attachWaiters[sid]?.let { return@withLock it }
            val snap = hotState.getSnapshot(sid)
            if (snap != null && snap.state !is AcpSessionStateValue.Detached) {
                if (attachedGateway(stored) != null && snap.state != AcpSessionStateValue.Attaching) return
                check(snap.state !is AcpSessionStateValue.Running) { "ACP turn is still being recovered." }
                commitState(sid, snap.detached(store.latestSeq(sid)))
            }
            closeGateway(sid)
            gw = openGateway(sid, stored.environmentId, stored.clientCommand, stored.clientArgs)
            try {
                check(hotState.tryBeginAttach(sid, stored.environmentId, gw.generation, gw.bridgeId, store.latestSeq(sid))) {
                    "ACP session is already attaching."
                }
            } catch (failure: Throwable) {
                closeGateway(sid, gw.bridgeId)
                withContext(NonCancellable) {
                    runCatching {
                        val snap = hotState.getSnapshot(sid)
                        if (snap?.state == AcpSessionStateValue.Attaching && snap.bridgeId == gw.bridgeId) {
                            commitState(sid, snap.detached(store.latestSeq(sid)))
                        }
                    }.onFailure { failure.addSuppressed(it) }
                }
                throw failure
            }
            attachWaiters[sid] = waiter
            catalogChanged()
            null
        }
        if (existing != null) return existing.await()
        try {
            val resumed = gw.bridge.resumeSession(stored.externalSessionId, stored.cwd, systemPromptAppend)
            sessionMutex(sid).withLock {
                check(store.getSession(sid) != null) { "ACP session was deleted." }
                val snap = hotState.getSnapshot(sid)
                check(snap?.state == AcpSessionStateValue.Attaching && snap.bridgeId == gw.bridgeId &&
                    gw.bridge.isOpen && isEnvironmentOnline(stored.environmentId)
                ) { "ACP bridge disconnected while attaching." }
                gw.externalSessionId = stored.externalSessionId
                if (resumed.configOptions.isNotEmpty()) {
                    store.updateSessionSnapshots(sid, lastConfig = resumed.configOptions)
                }
                val targetState = awaitingOrIdle(store.deriveTailAwaitingAnswer(sid))
                commitState(sid, snap.copy(state = targetState, latestSeq = store.latestSeq(sid)))
                if (drainQueue) {
                    drainQueuedLocked(stored)
                }
                if (resolveEffectiveState(sid) !is AcpSessionStateValue.Running) {
                    scheduleIdleReap(sid)
                }
            }
            waiter.complete(Unit)
        } catch (ex: Throwable) {
            closeGateway(sid, gw.bridgeId)
            waiter.completeExceptionally(ex)
            withContext(NonCancellable) {
                sessionMutex(sid).withLock {
                    val snap = hotState.getSnapshot(sid)
                    if (snap?.state == AcpSessionStateValue.Attaching && snap.bridgeId == gw.bridgeId) {
                        val reason = if (ex.message?.contains("not found", ignoreCase = true) == true) {
                            AcpDetachReason.ExternalMissing
                        } else {
                            AcpDetachReason.Disconnected
                        }
                        commitState(sid, snap.detached(store.latestSeq(sid), reason))
                    }
                }
            }
            throw ex
        } finally {
            attachWaiters.remove(sid, waiter)
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private suspend fun startTurnLocked(
        stored: StoredAcpSession,
        parts: List<AcpPromptPart>,
        control: AcpControlEnvelope? = null,
        autoContinuation: Boolean = false,
        answerAskId: Int? = null,
        turnId: String = UUID.randomUUID().toString(),
    ): AcpSessionStateValue.Running {
        val sid = stored.sessionId
        val gw = attachedGateway(stored) ?: error("ACP session is not attached.")
        check(hotState.getInflightControl(sid) == null) { "ACP control dispatch is still being recovered." }
        check(hotState.acquireTurnLease(sid, turnId, TurnLeaseTtlMs)) { "ACP session already has a live turn lease." }
        val runningState = AcpSessionStateValue.Running(turnId = turnId, phase = AcpRunningPhase.Started)
        try {
            idleReapJobs.remove(sid)?.cancel()
            val userPayload = buildJsonObject {
                val displayParts = if (answerAskId == null) parts else listOf(AcpPromptPart.Text("[Answer to ask #$answerAskId]"))
                put("parts", AcpContractJson.encodeToJsonElement(ListSerializer(AcpPromptPart.serializer()), displayParts))
                if (answerAskId != null) put(AnswerAskIdField, answerAskId)
                if (autoContinuation) put("auto_continuation", true)
                if (control != null) {
                    put(ControlCommandIdField, control.control.commandId)
                    put(ControlTurnIdField, turnId)
                }
            }.toString()
            commitState(sid, AcpHotSnapshot(runningState, store.latestSeq(sid), stored.environmentId, gw.generation, gw.bridgeId))
            val buffer = ActiveTurnBuffer(turnId, control = control, answerAskId = answerAskId, userPayload = userPayload)
            activeBuffers[sid] = buffer
            // Even shutdown between registration and dispatch must run the lease cleanup.
            activeTurnJobs[sid] = scope.launch(start = CoroutineStart.ATOMIC) { runTurn(stored, gw, parts, buffer) }
        } catch (failure: Throwable) {
            withContext(NonCancellable) { hotState.releaseTurnLease(sid, turnId) }
            throw failure
        }
        return runningState
    }

    private suspend fun writeTurnPromptLocked(
        stored: StoredAcpSession,
        gw: EnvGateway,
        buffer: ActiveTurnBuffer,
        send: suspend () -> Unit,
        awaiting: () -> Boolean,
    ): Boolean {
        val sid = stored.sessionId
        val snap = runningSnapshot(sid, buffer.turnId)
        if (snap == null || snap.bridgeId != gw.bridgeId || snap.generation != gw.generation ||
            !gatewayIsCurrent(stored, gw) || buffer.stopRequested
        ) return false
        if (buffer.control?.control is AcpControl.Resume && store.getSession(sid)?.archived != false) return false
        currentCoroutineContext().ensureActive()
        val control = buffer.control
        if (control != null && !hotState.claimControlForSend(sid, control.raw, buffer.turnId, gw.bridgeId)) return false
        try {
            check(withTimeoutOrNull(BridgePromptWriteTimeoutMs) { send(); true } == true) {
                "ACP prompt transport write timed out."
            }
        } catch (failure: Exception) {
            buffer.deliveryUnknown = true
            closeGateway(sid, gw.bridgeId)
            throw failure
        }
        buffer.awaitingResponse = awaiting
        val delivered = try {
            val record = appendRecord(sid, AcpCommitType.UserMessage, buffer.userPayload)
            buffer.promptWritten = true
            control?.let { hotState.clearInflightControl(sid, it.control.commandId) }
            snap.copy(latestSeq = record.commitIndex).also { commitState(sid, it) }
        } catch (failure: Exception) {
            if (control == null && !buffer.promptWritten) buffer.deliveryUnknown = true
            closeGateway(sid, gw.bridgeId)
            throw failure
        }
        // A replacement may have arrived before this turn crossed the dispatch fence.
        cancelForQueuedPromptLocked(stored, delivered, gw, buffer)
        return true
    }

    private suspend fun runTurn(
        stored: StoredAcpSession,
        gw: EnvGateway,
        parts: List<AcpPromptPart>,
        buffer: ActiveTurnBuffer,
    ) {
        val sid = stored.sessionId
        val turnId = buffer.turnId
        val job = checkNotNull(currentCoroutineContext()[Job])
        var stopped: StoppedTurn? = null
        var localCleanupComplete = false
        try {
            currentCoroutineContext().ensureActive()
            val result = coroutineScope {
                val renewer = launch {
                    while (isActive) {
                        delay(TurnLeaseRenewIntervalMs)
                        if (!hotState.renewTurnLease(sid, turnId, TurnLeaseTtlMs)) throw AcpTurnLeaseLost()
                    }
                }
                try {
                    gw.bridge.promptFenced(stored.externalSessionId, parts) { send, awaiting ->
                        sessionMutex(sid).withLock { writeTurnPromptLocked(stored, gw, buffer, send, awaiting) }
                    }
                } finally {
                    renewer.cancel()
                }
            }
            sessionMutex(sid).withLock {
                val snap = runningSnapshot(sid, turnId) ?: return@withLock
                flushText(sid, buffer)
                val seq = if (buffer.promptWritten && !buffer.userStop)
                    appendRecord(sid, AcpCommitType.TurnFinished, result.rawResultJson).commitIndex
                else store.latestSeq(sid)
                val usage = buffer.latestUsage ?: result.usage
                if (usage != null) store.updateSessionSnapshots(sid, lastUsage = usage)
                val pending = store.deriveTailAwaitingAnswer(sid)
                val next = when {
                    buffer.userStop -> AcpSessionStateValue.Stopped
                    !gatewayIsCurrent(stored, gw) && pending == null -> AcpSessionStateValue.Detached(AcpDetachReason.Disconnected)
                    else -> awaitingOrIdle(pending)
                }
                val event = when {
                    pending != null -> AcpStopEvent.AwaitingAnswer(sid, turnId, pending)
                    buffer.stopRequested || result.stopReason == "cancelled" -> AcpStopEvent.TurnCancelled(sid, turnId)
                    else -> AcpStopEvent.TurnCompleted(sid, turnId, result.stopReason, buffer.lastAssistantText, usage)
                }
                hotState.releaseTurnLease(sid, turnId)
                val currentBridge = gatewayIsCurrent(stored, gw)
                if (!currentBridge) closeGateway(sid, gw.bridgeId)
                commitState(sid, snap.copy(state = next, latestSeq = seq, bridgeId = snap.bridgeId.takeIf { currentBridge }))
                stopped = StoppedTurn(event, hotState.drainWaiters(sid))
                activeBuffers.remove(sid, buffer)
                activeTurnJobs.remove(sid, job)
                localCleanupComplete = true
                // No putative Idle consumer can pass this gate until local cleanup and handoff claim finish.
                if (activeBuffers[sid] == null) scheduleIdleReap(sid)
            }
        } catch (ex: Exception) {
            withContext(NonCancellable) {
                sessionMutex(sid).withLock {
                    val snap = runningSnapshot(sid, turnId) ?: return@withLock
                    val running = snap.state as AcpSessionStateValue.Running
                    val interrupted = !gw.bridge.isOpen || ex is CancellationException || ex is AcpTurnLeaseLost
                    flushText(sid, buffer)
                    stopped = clearZombieLocked(
                        stored, snap, running, ex.message ?: "ACP turn failed", interrupted = interrupted,
                    )
                }
            }
        } finally {
            withContext(NonCancellable) {
                if (!localCleanupComplete) {
                    sessionMutex(sid).withLock {
                        activeBuffers.remove(sid, buffer)
                        activeTurnJobs.remove(sid, job)
                        try {
                            clearTextKeys(buffer.activeThoughtKey, buffer.activeTextKey)
                        } finally {
                            if (runningSnapshot(sid, turnId) == null) hotState.releaseTurnLease(sid, turnId)
                            else registerWatchdog(stored) // Leave the lease to expire if settlement failed.
                        }
                    }
                }
                if (scope.isActive) stopped?.let { publishStop(it) }
            }
        }
        if (scope.isActive && stopped?.event?.let { it !is AcpStopEvent.TurnFailed } == true) {
            sessionMutex(sid).withLock {
                if (needsWatchdogLocked(stored)) registerWatchdog(stored) else hotState.removeWatchdog(sid)
                drainQueuedLocked(stored)
            }
        }
    }

    private suspend fun handleBridgeUpdate(sid: AcpSessionId, bridgeId: String, update: AcpV1SessionUpdate) {
        val gw = gateways[sid] ?: return
        if (gw.bridgeId != bridgeId || gw.externalSessionId != update.externalSessionId) return
        if (activeBuffers[sid] == null) return
        val ask = sessionMutex(sid).withLock {
            val buffer = activeBuffers[sid] ?: return
            val snap = runningSnapshot(sid, buffer.turnId)?.takeIf { it.bridgeId == bridgeId } ?: return
            if (buffer.stopRequested) return
            applyBridgeUpdate(sid, buffer, snap, update)?.let { it to buffer.turnId }
        }
        ask?.let { (entry, turnId) -> publishAskCreated(sid, entry, turnId) }
    }

    private suspend fun applyBridgeUpdate(
        sid: AcpSessionId, buffer: ActiveTurnBuffer, snap: AcpHotSnapshot, update: AcpV1SessionUpdate,
    ): AcpAskUserEntry? {
        val obj = update.updateObject
        val running = snap.state as AcpSessionStateValue.Running
        var activeTools = running.activeToolCalls
        var metadataChanged = false
        var appended = false
        var createdAsk: AcpAskUserEntry? = null
        when (update.updateType) {
            "agent_thought_chunk", "agent_message_chunk" -> {
                val text = (obj["content"] as? JsonObject)?.stringField("text")?.takeIf { it.isNotEmpty() } ?: return null
                val thought = update.updateType == "agent_thought_chunk"
                if (thought) {
                    if (buffer.activeTextKey != null) appended = flushText(sid, buffer)
                    buffer.thoughtBuf.append(text)
                    val key = buffer.activeThoughtKey ?: newTextKey().also { buffer.activeThoughtKey = it }
                    hotState.appendActiveText(key, text)
                } else {
                    if (buffer.activeThoughtKey != null) appended = flushText(sid, buffer)
                    recoveryFailures.remove(sid)
                    buffer.messageBuf.append(text)
                    val key = buffer.activeTextKey ?: newTextKey().also { buffer.activeTextKey = it }
                    hotState.appendActiveText(key, text)
                }
            }
            "tool_call", "tool_call_update" -> {
                val callId = obj.stringField("toolCallId") ?: return null
                if (normalizedAskCalls[sid]?.contains(callId) == true) return null
                appended = flushText(sid, buffer)
                val merged = JsonObject(buffer.toolCalls[callId].orEmpty() + obj)
                buffer.toolCalls[callId] = merged
                val name = merged.stringField("name")
                val status = merged.stringField("status")
                if (name == "ask_question" && status == "pending") {
                    val args = merged.nativeAskArgs()
                    if (args != null) {
                        createdAsk = createAskLocked(sid, args, AcpAskUserSource.AcpNative, waitForAnswer = false, snap = snap)
                        val recent = normalizedAskCalls.computeIfAbsent(sid) { linkedSetOf() }
                        recent.add(callId)
                        if (recent.size > MaxNormalizedAskCallsPerSession) recent.removeFirst()
                        buffer.toolCalls.remove(callId)
                        appended = true
                    }
                }
                activeTools = buffer.toolCalls.mapNotNull { (id, tool) ->
                    if (tool.stringField("name") == "ask_question" && tool.stringField("status") == "pending") return@mapNotNull null
                    val toolStatus = tool.stringField("status")?.takeIf { it in ActiveToolStatuses } ?: return@mapNotNull null
                    AcpActiveToolCall(
                        id, tool.stringField("title") ?: tool.stringField("name") ?: id, toolStatus, tool.stringField("kind"),
                        (tool.stringField("inputSummary") ?: tool.stringField("rawInput") ?: tool["rawInput"]?.toString())
                            ?.take(512),
                    )
                }
                // A full completion can replay after reattach/restart without a remembered call ID.
                val nativeAskCompletion = name == "ask_question" && status == "completed" && merged.nativeAskArgs() != null
                if ((status == "completed" || status == "failed") && !nativeAskCompletion) {
                    appendRecord(sid, AcpCommitType.ToolCall, merged.toString())
                    appended = true
                }
            }
            "usage_update" -> {
                val used = (obj["used"] as? JsonPrimitive)?.longOrNull ?: return null
                val size = (obj["size"] as? JsonPrimitive)?.longOrNull ?: 0L
                buffer.latestUsage = AcpContextUsage(used = used, size = size)
            }
            "config_option_update" -> {
                val stored = store.getSession(sid) ?: return null
                val opts = filterVisibleConfigOptions(
                    AcpV1Bridge.parseConfigOptions(obj["configOptions"] as? JsonArray),
                    isAgyCommand(stored.clientCommand),
                )
                if (opts.isNotEmpty() && opts != stored.lastConfig) {
                    metadataChanged = store.updateSessionSnapshots(sid, lastConfig = opts) != null
                }
            }
            "session_info_update" -> {
                val title = obj.stringField("title")?.takeIf { it.isNotBlank() } ?: return null
                if (title != store.getSession(sid)?.title) {
                    metadataChanged = store.updateSessionSnapshots(sid, title = title) != null
                }
            }
            "plan" -> {
                flushText(sid, buffer)
                appendRecord(sid, AcpCommitType.Plan, obj.toString())
                appended = true
            }
            else -> return null
        }
        val updated = running.copy(
            phase = if (running.phase == AcpRunningPhase.Cancelling) running.phase else AcpRunningPhase.Streaming,
            activeTextKey = buffer.activeTextKey,
            activeThoughtKey = buffer.activeThoughtKey,
            activeToolCalls = activeTools,
        )
        if (metadataChanged || running != updated || appended) {
            val seq = if (appended) store.latestSeq(sid) else snap.latestSeq
            commitState(sid, snap.copy(state = updated, latestSeq = seq))
        }
        return createdAsk
    }

    private suspend fun flushText(sid: AcpSessionId, buffer: ActiveTurnBuffer): Boolean {
        val wroteCommit = buffer.thoughtBuf.isNotEmpty() || buffer.messageBuf.isNotEmpty()
        if (buffer.thoughtBuf.isNotEmpty()) {
            appendRecord(sid, AcpCommitType.Reasoning, buildJsonObject { put("text", buffer.thoughtBuf.toString()) }.toString())
            buffer.thoughtBuf.clear()
        }
        if (buffer.messageBuf.isNotEmpty()) {
            val text = buffer.messageBuf.toString()
            appendRecord(sid, AcpCommitType.AssistantMessage, buildJsonObject { put("text", text) }.toString())
            buffer.lastAssistantText = text.takeIf { it.isNotBlank() } ?: buffer.lastAssistantText
            buffer.messageBuf.clear()
        }
        if (!clearTextKeys(buffer.activeThoughtKey, buffer.activeTextKey)) buffer.textCleanupFailed = true
        buffer.activeThoughtKey = null
        buffer.activeTextKey = null
        return wroteCommit
    }

    private suspend fun clearTextKeys(vararg keys: String?): Boolean {
        var success = true
        for (key in keys.filterNotNull()) {
            try {
                hotState.clearActiveText(key)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                success = false
                AcpServiceLogger.warn(failure) { "Could not clear finalized ACP text." }
            }
        }
        return success
    }

    private fun newTextKey(): String {
        val uuid = UUID.randomUUID()
        val bytes = ByteBuffer.allocate(16).putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits).array()
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private data class StoppedTurn(val event: AcpStopEvent, val waiters: Set<Int>)
    private suspend fun appendRecord(sid: AcpSessionId, type: AcpCommitType, payload: String): AcpCommitRecord =
        store.appendCommit(sid, type, payload).also {
            if (type == AcpCommitType.ToolCall || type == AcpCommitType.AssistantMessage || type == AcpCommitType.Plan) {
                recoveryFailures.remove(sid)
            }
        }

    private suspend fun runningSnapshot(sid: AcpSessionId, turnId: String): AcpHotSnapshot? =
        hotState.getSnapshot(sid)?.takeIf { (it.state as? AcpSessionStateValue.Running)?.turnId == turnId }

    private fun AcpHotSnapshot.detached(
        seq: Int, reason: AcpDetachReason = AcpDetachReason.Disconnected,
    ): AcpHotSnapshot = copy(state = AcpSessionStateValue.Detached(reason), latestSeq = seq, bridgeId = null)

    private enum class InflightOutcome { None, Delivered, Unknown }

    /** Only call under the session lock when the sender cannot still write. */
    private suspend fun settleInflightLocked(sid: AcpSessionId): InflightOutcome {
        val inflight = hotState.getInflightControl(sid) ?: return InflightOutcome.None
        val commandId = inflight.envelope.control.commandId
        closeGateway(sid, inflight.bridgeId)
        var before = store.latestSeq(sid)
        var outcome: InflightOutcome? = null
        val from = inflight.afterSeq + 1
        while (before >= from && outcome == null) {
            val page = store.queryCommits(
                sid, from, before, setOf(AcpCommitType.UserMessage, AcpCommitType.Error), AcpCommitDirection.Desc, 32,
            ).records
            if (page.isEmpty()) break
            for (record in page.asReversed()) {
                val payload = record.parsePayload()
                val matches = payload?.stringField(ControlCommandIdField) == commandId &&
                    payload.stringField(ControlTurnIdField)?.let { it == inflight.turnId } != false
                if (matches) {
                    outcome = if (record.type == AcpCommitType.UserMessage) InflightOutcome.Delivered else InflightOutcome.Unknown
                    break
                }
                if (record.type == AcpCommitType.UserMessage) break
            }
            if (page.any { it.type == AcpCommitType.UserMessage }) break
            before = page.first().commitIndex - 1
        }
        if (outcome == null) {
            appendRecord(sid, AcpCommitType.Error, buildJsonObject {
                put("message", DeliveryUnknownMessage)
                put(ControlCommandIdField, commandId)
                put(ControlTurnIdField, inflight.turnId)
            }.toString())
            outcome = InflightOutcome.Unknown
        }
        // PG first: a crash while recording an unknown outcome must not erase the evidence.
        hotState.clearInflightControl(sid, commandId)
        return outcome
    }

    private suspend fun clearZombieLocked(
        stored: StoredAcpSession,
        snap: AcpHotSnapshot,
        running: AcpSessionStateValue.Running,
        message: String,
        interrupted: Boolean = true,
    ): StoppedTurn {
        val sid = stored.sessionId
        snap.bridgeId?.let { closeGateway(sid, it) }
        val buffer = activeBuffers[sid]?.takeIf { it.turnId == running.turnId }
        val inflight = settleInflightLocked(sid)
        val tail = store.deriveTailState(sid)
        val unknown = inflight == InflightOutcome.Unknown || buffer?.deliveryUnknown == true
        val reason = if (unknown) DeliveryUnknownMessage else message
        if (inflight != InflightOutcome.Unknown && !tail.stopped && buffer?.stopRequested != true &&
            (unknown || buffer?.promptWritten == true || inflight == InflightOutcome.Delivered ||
                (buffer == null && tail.interrupted && hotState.peekControl(sid) == null))
        ) {
            appendRecord(sid, AcpCommitType.Error, buildJsonObject {
                put("message", reason)
                if (unknown && buffer?.answerAskId != null) put(AnswerAskIdField, buffer.answerAskId)
                if (!unknown && interrupted && running.phase != AcpRunningPhase.Cancelling) put("interrupted", true)
            }.toString())
        }
        clearTextKeys(running.activeThoughtKey, running.activeTextKey)
        hotState.releaseTurnLease(sid, running.turnId)
        val seq = store.latestSeq(sid)
        val next = when {
            tail.stopped -> AcpSessionStateValue.Stopped
            tail.pendingAsk != null -> AcpSessionStateValue.AwaitingAnswer
            else -> AcpSessionStateValue.Detached(AcpDetachReason.Disconnected)
        }
        commitState(sid, snap.copy(state = next, latestSeq = seq, bridgeId = null))
        if (buffer != null && nowMs() >= (reconnectNotBefore[stored.environmentId] ?: 0L)) hotState.removeWatchdog(sid)
        if (sid !in recovering) scheduleRetryLocked(stored)
        val event = when {
            tail.pendingAsk != null -> AcpStopEvent.AwaitingAnswer(sid, running.turnId, tail.pendingAsk)
            tail.stopped || buffer?.stopRequested == true -> AcpStopEvent.TurnCancelled(sid, running.turnId)
            else -> AcpStopEvent.TurnFailed(sid, running.turnId, reason)
        }
        return StoppedTurn(event, hotState.drainWaiters(sid))
    }

    private suspend fun publishStop(stopped: StoppedTurn) {
        try {
            onStopEvent(stopped.event, stopped.waiters)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AcpServiceLogger.warn(failure) { "Could not publish ACP stop event for ${stopped.event.sessionId.value}." }
        }
    }

    private suspend fun publishCurrentState(sid: AcpSessionId) {
        val snap = hotState.getSnapshot(sid)
        if (snap == null) catalogChanged() else commitState(sid, snap)
    }

    private suspend fun drainQueuedLocked(stored: StoredAcpSession) {
        val sid = stored.sessionId
        if (activeBuffers[sid] != null || hotState.getInflightControl(sid) != null) return
        val state = resolveEffectiveState(sid)
        if ((state != AcpSessionStateValue.Idle && state != AcpSessionStateValue.AwaitingAnswer && state != AcpSessionStateValue.Stopped) ||
            attachedGateway(stored) == null
        ) return
        val asks = store.readAskLedger(sid, resolveContinuations = true)
        val continuation = asks.continuations.firstOrNull()
        if (continuation != null) {
            val entry = asks.requireEntry(continuation)
            val answer = checkNotNull(entry.answer)
            val prompt = buildJsonObject {
                put("askId", entry.askId)
                put("questions", AcpContractJson.encodeToJsonElement(AcpAskUserArgs.serializer(), entry.arguments))
                put("response", AcpContractJson.encodeToJsonElement(AcpAskUserAnswer.serializer(), answer))
            }
            startTurnLocked(
                stored,
                listOf(AcpPromptPart.Text("[User answered your questions]\n$prompt")),
                answerAskId = continuation,
            )
            return
        }
        if (asks.pending != null) return
        val envelope = hotState.peekControl(sid) ?: return
        if (envelope.control is AcpControl.Resume && store.getSession(sid)?.archived != false) return
        val parts = when (val control = envelope.control) {
            is AcpControl.Prompt -> control.parts
            is AcpControl.SchedulePrompt -> control.parts
            is AcpControl.Resume -> listOf(AcpPromptPart.Text(ContinuationPrompt))
        }
        startTurnLocked(stored, parts, control = envelope, autoContinuation = envelope.control is AcpControl.Resume)
    }

    private suspend fun cancelForQueuedPromptLocked(
        stored: StoredAcpSession, snap: AcpHotSnapshot, gw: EnvGateway, buffer: ActiveTurnBuffer,
    ) {
        val sid = stored.sessionId
        val running = snap.state as AcpSessionStateValue.Running
        if (buffer.replacementRequested && buffer.promptWritten && !buffer.stopRequested && buffer.turnId == running.turnId &&
            running.phase != AcpRunningPhase.Cancelling && store.deriveTailAwaitingAnswer(sid) == null &&
            hotState.listControls(sid).any { it.control is AcpControl.Prompt }
        ) requestTurnCancelLocked(stored, snap, gw, buffer)
    }

    private suspend fun resumeAfterAnswer(sid: AcpSessionId, replacementTurnId: String? = null) {
        try {
            val stored = sessionMutex(sid).withLock {
                val stored = store.getSession(sid) ?: return
                if (!isEnvironmentOnline(stored.environmentId)) return
                when (resolveEffectiveState(sid)) {
                    is AcpSessionStateValue.Running -> {
                        val snap = hotState.getSnapshot(sid) ?: return
                        val buffer = activeBuffers[sid] ?: return
                        val gw = attachedGateway(stored) ?: return
                        if (buffer.turnId == replacementTurnId) {
                            buffer.replacementRequested = true
                            cancelForQueuedPromptLocked(stored, snap, gw, buffer)
                        }
                        return
                    }
                    AcpSessionStateValue.Attaching -> return
                    else -> Unit
                }
                if (attachedGateway(stored) != null) {
                    drainQueuedLocked(stored)
                    return
                }
                val asks = store.readAskLedger(sid, resolveContinuations = true)
                if (asks.continuations.isEmpty() && (asks.pending != null || hotState.peekControl(sid) == null)) return
                stored
            }
            attachSession(stored)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AcpServiceLogger.warn(failure) { "Could not resume ACP session ${sid.value} after an answer; delivery stays pending." }
        }
    }

    private suspend fun needsWatchdogLocked(stored: StoredAcpSession): Boolean {
        if (stored.archived) return false
        val sid = stored.sessionId
        if (hotState.getInflightControl(sid) != null) return true
        if (activeTurnJobs[sid]?.isActive != true && hotState.getSnapshot(sid)?.state is AcpSessionStateValue.Running) return true
        val tail = store.deriveTailState(sid)
        if (tail.pendingAsk != null) return false
        return hotState.peekControl(sid) != null || tail.interrupted ||
            store.readAskLedger(sid, resolveContinuations = true).continuations.isNotEmpty()
    }

    private suspend fun registerWatchdog(stored: StoredAcpSession) {
        if (!enableWatchdog || stored.archived) return
        hotState.scheduleWatchdog(
            stored.sessionId, nowMs() + watchdogBackoffMs.first(), onlyIfAbsent = true,
        )
    }

    private suspend fun scheduleRetryLocked(stored: StoredAcpSession) {
        if (!enableWatchdog || !needsWatchdogLocked(stored)) return
        val sid = stored.sessionId
        if (activeTurnJobs[sid]?.isActive == true && hotState.getSnapshot(sid)?.state is AcpSessionStateValue.Running) return
        val now = nowMs()
        val settledAt = reconnectNotBefore[stored.environmentId] ?: 0L
        if (now < settledAt) {
            hotState.scheduleWatchdog(sid, settledAt, onlyIfAbsent = true)
            return
        }
        val attempt = recoveryFailures.getOrDefault(sid, 0)
        val delayMs = watchdogBackoffMs[attempt]
        recoveryFailures[sid] = (attempt + 1).coerceAtMost(watchdogBackoffMs.lastIndex)
        hotState.scheduleWatchdog(sid, now + delayMs, onlyIfAbsent = true)
        AcpServiceLogger.debug { "ACP watchdog retry scheduled for session ${sid.value}; backoff=${delayMs}ms." }
    }

    private suspend fun sweepSafely() {
        try {
            val now = nowMs()
            val expired = hotState.listExpiredTurnLeases(now).toSet()
            val candidates = hotState.claimDueWatchdog(now, 128)
            for (sid in (expired + candidates)) {
                if (!recovering.add(sid)) {
                    hotState.scheduleWatchdog(sid, now + watchdogBackoffMs.first(), onlyIfAbsent = true)
                    continue
                }
                scope.launch {
                    try {
                        recoverSession(sid, expiredAt = now.takeIf { sid in expired })
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        AcpServiceLogger.warn(failure) { "ACP recovery failed for session ${sid.value}." }
                    } finally {
                        try {
                            sessionMutex(sid).withLock {
                                store.getSession(sid)?.let { scheduleRetryLocked(it) }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            AcpServiceLogger.warn(failure) { "Could not reschedule ACP recovery for session ${sid.value}." }
                            hotState.scheduleWatchdog(sid, nowMs() + watchdogBackoffMs.first(), onlyIfAbsent = true)
                        } finally {
                            recovering.remove(sid)
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AcpServiceLogger.warn(failure) { "ACP watchdog sweep failed." }
        }
    }

    private data class RecoveryIntent(val interruptedSeq: Int?)

    private suspend fun recoverSession(sid: AcpSessionId, expiredAt: Long?) {
        var stopped: StoppedTurn? = null
        val intent = sessionMutex(sid).withLock {
            val expired = expiredAt != null && hotState.removeExpiredTurnLease(sid, expiredAt)
            val stored = store.getSession(sid) ?: return
            val snap = hotState.getSnapshot(sid)
            val running = snap?.state as? AcpSessionStateValue.Running
            val job = activeTurnJobs[sid]
            if (job != null && !job.isCompleted) {
                if (expired) job.cancel(CancellationException("ACP turn lease expired."))
                return
            }
            if (hotState.hasLiveTurnLease(sid, nowMs())) return
            if (running != null) {
                stopped = clearZombieLocked(stored, snap, running, "ACP turn was interrupted.")
            } else if (settleInflightLocked(sid) != InflightOutcome.None) {
                val seq = store.latestSeq(sid)
                if (snap != null) commitState(sid, snap.detached(seq))
                else catalogChanged()
            }
            if (stored.archived || !isEnvironmentOnline(stored.environmentId) ||
                nowMs() < (reconnectNotBefore[stored.environmentId] ?: 0L) || attachWaiters.containsKey(sid)
            ) return@withLock null
            val tail = store.deriveTailState(sid)
            if (tail.pendingAsk != null) return@withLock null
            val seq = store.latestSeq(sid)
            if (hotState.peekControl(sid) != null ||
                store.readAskLedger(sid, resolveContinuations = true).continuations.isNotEmpty()
            ) {
                RecoveryIntent(interruptedSeq = null)
            } else if (tail.interrupted) {
                val current = hotState.getSnapshot(sid)
                if (current != null && current.state !is AcpSessionStateValue.Detached) {
                    closeGateway(sid)
                    commitState(sid, current.detached(seq))
                }
                RecoveryIntent(interruptedSeq = seq)
            } else {
                null
            }
        }
        stopped?.let { publishStop(it) }
        if (intent == null) return
        val stored = store.getSession(sid) ?: return
        if (stored.archived) return
        attachSession(stored, drainQueue = false)
        sessionMutex(sid).withLock {
            if (store.getSession(sid)?.archived != false ||
                nowMs() < (reconnectNotBefore[stored.environmentId] ?: 0L)
            ) return@withLock
            val interruptedSeq = intent.interruptedSeq
            if (interruptedSeq == null) {
                drainQueuedLocked(stored)
            } else if (resolveEffectiveState(sid) == AcpSessionStateValue.Idle && store.latestSeq(sid) == interruptedSeq &&
                activeBuffers[sid] == null && store.deriveTailState(sid).interrupted && hotState.peekControl(sid) == null
            ) {
                val commandId = "resume:$interruptedSeq"
                hotState.enqueueControl(sid, AcpControl.Resume(commandId, nowMs()))
                AcpServiceLogger.info { "ACP watchdog queued a continuation for session ${sid.value} after commit $interruptedSeq." }
                drainQueuedLocked(stored)
            }
        }
    }

    private suspend fun attachedGateway(stored: StoredAcpSession): EnvGateway? {
        val snap = hotState.getSnapshot(stored.sessionId) ?: return null
        return gateways[stored.sessionId]?.takeIf { it.bridgeId == snap.bridgeId && it.generation == snap.generation && gatewayIsCurrent(stored, it) }
    }

    private fun gatewayIsCurrent(stored: StoredAcpSession, gw: EnvGateway): Boolean {
        val env = envProvider.resolveEnvironmentById(stored.environmentId)
        return gateways[stored.sessionId] === gw && gw.bridge.isOpen && env?.online == true &&
            (env.generation == null || env.generation == gw.generation)
    }

    private fun closeGateway(sid: AcpSessionId, bridgeId: String? = null) {
        val gw = gateways[sid] ?: return
        if ((bridgeId == null || gw.bridgeId == bridgeId) && gateways.remove(sid, gw)) gw.bridge.close()
    }

    private suspend fun openGateway(
        sid: AcpSessionId, environmentId: String, command: String, args: List<String>,
    ): EnvGateway {
        val (generation, transport) = envProvider.openTransport(environmentId, command, args, sid)
        val bridgeId = transport.bridgeId ?: "acp-${UUID.randomUUID()}"
        val bridge = AcpV1Bridge(
            scope = scope,
            transport = transport,
            onSessionUpdate = { update ->
                try {
                    handleBridgeUpdate(sid, bridgeId, update)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AcpServiceLogger.warn(failure) { "Could not apply ACP ${update.updateType} update." }
                }
            },
        )
        val gw = EnvGateway(environmentId, generation, bridgeId, bridge)
        if (gateways.putIfAbsent(sid, gw) != null) {
            bridge.close()
            error("ACP session already owns a bridge.")
        }
        if (!scope.isActive) {
            closeGateway(sid, bridgeId)
            throw CancellationException("ACP session service is closed.")
        }
        return gw
    }

    private fun scheduleIdleReap(sessionId: AcpSessionId) {
        if (idleDetachTimeoutMs <= 0L) return
        idleReapJobs.remove(sessionId)?.cancel()
        idleReapJobs[sessionId] = scope.launch {
            val self = checkNotNull(currentCoroutineContext()[Job])
            delay(idleDetachTimeoutMs)
            sessionMutex(sessionId).withLock {
                if (idleReapJobs[sessionId] !== self) return@withLock
                val state = resolveEffectiveState(sessionId)
                if ((state == AcpSessionStateValue.Idle || state == AcpSessionStateValue.AwaitingAnswer) &&
                    activeTurnJobs[sessionId]?.isActive != true && hotState.peekControl(sessionId) == null
                ) {
                    val stored = store.getSession(sessionId) ?: return@withLock
                    val gw = gateways[sessionId]
                    closeGateway(sessionId)
                    commitState(
                        sessionId = sessionId,
                        snapshot = AcpHotSnapshot(
                            state = AcpSessionStateValue.Detached(AcpDetachReason.IdleEvicted),
                            latestSeq = store.latestSeq(sessionId),
                            environmentId = stored.environmentId,
                            generation = gw?.generation,
                            bridgeId = null,
                        ),
                    )
                }
                idleReapJobs.remove(sessionId, self)
            }
        }
    }

    private suspend fun resolveEffectiveState(sessionId: AcpSessionId): AcpSessionStateValue {
        val stored = store.getSession(sessionId) ?: return AcpSessionStateValue.Detached(AcpDetachReason.NeverAttached)
        if (!isEnvironmentOnline(stored.environmentId)) {
            return AcpSessionStateValue.Detached(AcpDetachReason.Disconnected)
        }
        return hotState.getSnapshot(sessionId)?.state ?: AcpSessionStateValue.Detached(AcpDetachReason.NeverAttached)
    }

    private fun isEnvironmentOnline(environmentId: String): Boolean =
        envProvider.resolveEnvironmentById(environmentId)?.online == true

    private suspend fun toSummary(stored: StoredAcpSession): AcpSessionSummary {
        val env = envProvider.resolveEnvironmentById(stored.environmentId)
        val online = env?.online == true
        val view = hotState.readCatalogHotStates(listOf(stored.sessionId)).getValue(stored.sessionId)
        val hot = view.snapshot?.state ?: AcpSessionStateValue.Detached()
        val pendingInputs = view.pendingInputs
        val latestSeq = store.latestSeq(stored.sessionId)
        val tail = if (latestSeq < 0) AcpTailState()
        else store.deriveTailStatesBatch(mapOf(stored.sessionId to latestSeq)).getValue(stored.sessionId)
        val raw = projectDurableStop(stored.sessionId, hot, tail)
        return sessionSummary(
            stored, env, online, raw, latestSeq, view.queueSize, tail.pendingAsk, pendingInputs, tail.interrupted,
        )
    }

    private fun projectDurableStop(sid: AcpSessionId, hot: AcpSessionStateValue, tail: AcpTailState): AcpSessionStateValue {
        if (!tail.stopped) return hot
        val live = activeBuffers[sid]
        return if (hot is AcpSessionStateValue.Running && live?.turnId == hot.turnId && !live.userStop) hot
        else AcpSessionStateValue.Stopped
    }

    private fun sessionSummary(
        stored: StoredAcpSession,
        env: AcpEnvironmentDescriptor?,
        online: Boolean,
        raw: AcpSessionStateValue,
        latestSeq: Int,
        pendingInputCount: Int,
        pendingAsk: AcpAskUserEntry?,
        pendingInputs: List<QueuedAcpPrompt>,
        interrupted: Boolean,
    ): AcpSessionSummary =
        AcpSessionSummary(
            sessionId = stored.sessionId,
            clientName = stored.clientName,
            environmentName = env?.displayName ?: stored.environmentId,
            cwd = stored.cwd,
            title = stored.title,
            archived = stored.archived,
            online = online,
            state = projectState(raw, online, pendingAsk),
            latestSeq = latestSeq,
            pendingInputCount = pendingInputCount,
            configOptions = filterVisibleConfigOptions(stored.lastConfig, isAgyCommand(stored.clientCommand)),
            usage = stored.lastUsage,
            createdAt = stored.createdAt,
            updatedAt = stored.updatedAt,
            clientConfigId = stored.clientConfigId,
            pendingAsk = pendingAsk,
            pendingInputs = pendingInputs,
            awaitingRecovery = !stored.archived && pendingAsk == null && raw !is AcpSessionStateValue.Running &&
                (interrupted || pendingInputCount > 0),
        )

    private fun projectState(
        state: AcpSessionStateValue, online: Boolean, pendingAsk: AcpAskUserEntry?,
    ): AcpSessionStateValue = when {
        pendingAsk != null && (!online || (state !is AcpSessionStateValue.Running && state != AcpSessionStateValue.Attaching)) ->
            AcpSessionStateValue.AwaitingAnswer
        state == AcpSessionStateValue.Stopped -> state
        !online -> AcpSessionStateValue.Detached(AcpDetachReason.Disconnected)
        state == AcpSessionStateValue.AwaitingAnswer && pendingAsk == null -> AcpSessionStateValue.Idle
        else -> state
    }
}
