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
import io.github.stream29.kodex.acp.contract.AcpEventPage
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpProvider
import io.github.stream29.kodex.acp.contract.AcpReadView
import io.github.stream29.kodex.acp.contract.AcpRecord
import io.github.stream29.kodex.acp.contract.AcpRunningPhase
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionStreamEvent
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.acp.contract.AcpSourceConfig
import io.github.stream29.kodex.acp.contract.AcpStopEvent
import io.github.stream29.kodex.acp.contract.AcpSubmitDisposition
import io.github.stream29.kodex.acp.contract.AcpSubmitReason
import io.github.stream29.kodex.acp.contract.AcpSubmitReceipt
import io.github.stream29.kodex.acp.contract.AcpSubmitResult
import io.github.stream29.kodex.acp.contract.AcpSubmitStatus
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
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
import java.security.MessageDigest
import kotlin.time.Clock

private val AcpServiceLogger = KotlinLogging.logger {}
private const val TurnLeaseTtlMs = 15_000L
private const val TurnLeaseRenewIntervalMs = 5_000L
private const val BridgeCancelWriteTimeoutMs = 3_000L
private const val BridgePromptWriteTimeoutMs = 20_000L
private const val ContinuationPrompt = "Connection was briefly interrupted; please continue your previous task."
private val ActiveToolStatuses = setOf("pending", "in_progress", "running")
private class AcpTurnLeaseLost : IllegalStateException("ACP turn lease expired.")

/** Environment lookup and transport factory injected by Cloud Backend's `EnvironmentConnectionHub`. */
public interface AcpEnvironmentBridgeProvider {
    public fun listAcpEnvironments(): List<AcpEnvironmentDescriptor>
    public fun resolveEnvironmentByName(name: String): AcpEnvironmentDescriptor?
    public fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor?
    public suspend fun openTransport(
        environmentId: String,
        command: String? = null,
        args: List<String> = emptyList(),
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
 * - 5-state admissibility machine with `!online => Detached`
 * - Detach preserves `:queue`; explicit stop/delete clears it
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
    private val submitTimeoutMs: Long = 20_000L,
) : AcpEnvironmentCommandRouter, AutoCloseable {
    private val scope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val systemPromptAppend = if (injectKodexSystemPrompt) renderAcpSystemPromptAppend() else null
    private val submitOwner = UUID.randomUUID().toString()
    private val submitLedger get() = store.submitLedger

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
    private val lastAutoResumeSeq = ConcurrentHashMap<AcpSessionId, Int>()
    private val askWaiters = ConcurrentHashMap<AcpSessionId, MutableMap<Int, MutableSet<CompletableDeferred<AcpAskUserAnswer>>>>()

    // Per-turn streaming accumulator (kept in memory during Running, flushed PG-first on block/turn end)
    private class ActiveTurnBuffer(
        val turnId: String,
        val autoContinuation: Boolean,
        val thoughtBuf: StringBuilder = StringBuilder(),
        val messageBuf: StringBuilder = StringBuilder(),
        var activeTextKey: String? = null,
        var activeThoughtKey: String? = null,
        val toolCalls: LinkedHashMap<String, JsonObject> = linkedMapOf(),
        val normalizedAskCalls: MutableSet<String> = mutableSetOf(),
        var latestUsage: AcpContextUsage? = null,
        var lastAssistantText: String? = null,
        val submitCommandId: String? = null,
        var sealed: Boolean = false,
        var awaitingResponse: (() -> Boolean)? = null,
        var cancelGranted: Boolean = false,
        var textCleanupFailed: Boolean = false,
    )

    private val activeBuffers = ConcurrentHashMap<AcpSessionId, ActiveTurnBuffer>()
    private val recordBroadcast = MutableSharedFlow<Pair<AcpSessionId, AcpRecord>>(extraBufferCapacity = 256)

    init {
        require(submitTimeoutMs > 0L)
        if (enableWatchdog) {
            require(watchdogIntervalMs > 0L)
            this.scope.launch(CoroutineName("AcpTurnWatchdog")) {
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

    private suspend fun commitState(sessionId: AcpSessionId, snapshot: AcpHotSnapshot, clearQueue: Boolean = false) {
        hotState.commitState(sessionId, snapshot, clearQueue)
        catalogChanged()
    }

    public fun streamCatalogNonce(): Flow<Long> = catalogNonce.asStateFlow()
    public fun followActiveText(textKey: String): Flow<String> = hotState.followActiveText(textKey)

    // --- Environments & Configs ---

    public fun listEnvironments(): List<AcpEnvironmentSummary> =
        envProvider.listAcpEnvironments()
            .filter { it.agyAcp }
            .map { AcpEnvironmentSummary(it.displayName, AcpProvider.Agy, it.online) }

    public suspend fun listConfigs(): List<AcpSourceConfig> = store.listConfigs()

    public suspend fun upsertConfig(provider: AcpProvider, defaults: Map<String, String>): AcpSourceConfig =
        store.upsertConfig(provider, defaults).also { catalogChanged() }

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

    private fun isAgyCommand(command: String?): Boolean {
        if (command == null) return true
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
        val pendingAsks = buildMap {
            rows.asSequence().filter { it.latestSeq >= 0 }.chunked(AcpCatalogTailBatchSize).forEach { batch ->
                putAll(store.deriveTailAwaitingAnswerBatch(batch.associate { it.session.sessionId to it.latestSeq }))
            }
        }
        return rows.map { (session, latestSeq) ->
            val env = environments[session.environmentId]
            val online = session.isOnline(env)
            val view = hot.getValue(session.sessionId)
            val raw = view.snapshot?.state ?: AcpSessionStateValue.Detached()
            sessionSummary(
                session, env, online, raw, latestSeq, view.queueSize, pendingAsks[session.sessionId], view.pendingInputs,
            )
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
    ): AcpEventPage = store.readEvents(sessionId, afterSeq, beforeSeq, limit, view)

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
            requireStoredSession(sessionId)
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
        submitLedger.pending(sid).firstOrNull { it.receipt.status == AcpSubmitStatus.WaitingOld }?.let {
            settleSubmitLocked(it, AcpSubmitReason.AskPending)
        }
        publishAskStateLocked(sid, snap, updated, record.commitIndex)
        return entry
    }

    private suspend fun appendAskSnapshot(sid: AcpSessionId, ledger: AcpAskLedger): AcpCommitRecord =
        appendRecord(sid, AcpCommitType.AskUserSnapshot, AcpContractJson.encodeToString(AcpAskLedger.serializer(), ledger))

    private suspend fun publishAskStateLocked(sid: AcpSessionId, snap: AcpHotSnapshot?, ledger: AcpAskLedger, seq: Int) {
        val snapshot = snap ?: AcpHotSnapshot()
        val state = when (val current = snapshot.state) {
            AcpSessionStateValue.Idle, is AcpSessionStateValue.AwaitingAnswer -> awaitingOrIdle(ledger.pending)
            else -> current
        }
        commitState(sid, snapshot.copy(state = state, latestSeq = seq))
    }

    private fun awaitingOrIdle(entry: AcpAskUserEntry?): AcpSessionStateValue =
        entry?.let { AcpSessionStateValue.AwaitingAnswer(it.legacyQuestions()) } ?: AcpSessionStateValue.Idle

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
        val updated = store.setArchived(sessionId, archived)
            ?: throw NoSuchElementException("ACP session ${sessionId.value} not found.")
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
        onDeleteSession(sessionId)
        if (snap == null) {
            hotState.clearQueue(sessionId)
        } else {
            hotState.commitState(sessionId, snap.detached(snap.latestSeq, AcpDetachReason.ExplicitlyClosed), clearQueue = true)
        }
        store.deleteSession(sessionId).also {
            if (it) {
                askWaiters.remove(sessionId)?.values?.flatten()?.forEach { waiter ->
                    waiter.completeExceptionally(NoSuchElementException("ACP session ${sessionId.value} was deleted."))
                }
                lastAutoResumeSeq.remove(sessionId)
                catalogChanged()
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
        environmentId: String?,
        provider: AcpProvider,
        cwd: String,
        configOverrides: Map<String, String>,
        initialParts: List<AcpPromptPart>?,
        clientConfigId: String?,
    ): AcpSessionSummary {
        val client = clientConfigId?.let { requireClientConfig(it) }
        require(client == null || environmentId == null || environmentId == client.environmentId) {
            "ACP client profile is bound to a different environment."
        }
        val targetId = requireNotNull(client?.environmentId ?: environmentId) { "An ACP environment is required." }
        val env = envProvider.resolveEnvironmentById(targetId)
            ?: throw IllegalArgumentException("Unknown environment '$targetId'.")
        require(env.online && (client != null || env.agyAcp)) { "Environment '${env.displayName}' is unavailable for ACP." }

        val isAgy = isAgyCommand(client?.command)
        val sourceDefaults = client?.defaults ?: store.getConfig(provider)?.defaults.orEmpty()
        val mergedOverrides = buildMap {
            putAll(sourceDefaults)
            putAll(configOverrides)
            if (isAgy) put("mode", "accept-edits")
        }
        val sid = store.allocateSessionId()
        val defaultTitle = cwd.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').ifBlank { cwd }
        var registered = false
        val stored = try {
            val gw = openGateway(sid, targetId, client?.command, client?.args.orEmpty())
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
            if (client != null && store.cacheClientConfigOptions(client, visibleConfig) != null) catalogChanged()
            sessionMutex(sid).withLock {
                withContext(NonCancellable) {
                    check(gw.bridge.isOpen) { "ACP bridge closed before session registration." }
                    val row = store.createSession(
                        environmentId = targetId,
                        externalSessionId = opened.externalSessionId,
                        provider = provider,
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
            submitPrompt(stored.sessionId, initialParts)
        }
        return toSummary(store.getSession(stored.sessionId) ?: stored)
    }

    override suspend fun submitPrompt(
        sessionId: AcpSessionId,
        parts: List<AcpPromptPart>,
    ): AcpSubmitResult {
        require(parts.isNotEmpty()) { "Prompt must not be empty." }
        val stored = store.getSession(sessionId)
            ?: throw NoSuchElementException("ACP session ${sessionId.value} not found.")
        val messageId = UUID.randomUUID().toString()

        suspend fun submitLocked(): AcpSubmitResult? {
            requireStoredSession(sessionId)
            val state = resolveEffectiveState(sessionId)
            val asks = store.readAskLedger(sessionId, resolveContinuations = true)
            if (state is AcpSessionStateValue.Running || state == AcpSessionStateValue.Attaching ||
                asks.pending != null || asks.continuations.isNotEmpty() || submitLedger.pending(sessionId).isNotEmpty()
            ) {
                val snapshot = hotState.getSnapshot(sessionId)
                hotState.enqueuePrompt(sessionId, QueuedAcpPrompt(messageId, parts, System.currentTimeMillis()))
                if (snapshot == null) commitState(sessionId, AcpHotSnapshot(state, store.latestSeq(sessionId)))
                else catalogChanged()
                return AcpSubmitResult(sessionId, messageId, queued = true, state = state)
            }
            check(stored.isOnline(envProvider.resolveEnvironmentById(stored.environmentId))) {
                "Target environment for ACP session ${sessionId.value} is offline."
            }
            if (attachedGateway(stored) == null || state is AcpSessionStateValue.Detached) return null
            return AcpSubmitResult(sessionId, messageId, queued = false, state = startTurnLocked(stored, parts))
        }

        sessionMutex(sessionId).withLock { submitLocked()?.let { return it } }
        attachSession(stored)
        return sessionMutex(sessionId).withLock {
            submitLocked() ?: error("ACP session ${sessionId.value} failed to attach.")
        }
    }

    /**
     * Idempotent human submission. Legacy callers without command IDs continue to use FIFO.
     * Once admitted, the command belongs to the ACP runtime, not to the requesting HTTP call.
     */
    public suspend fun submitPrompt(
        sessionId: AcpSessionId,
        parts: List<AcpPromptPart>,
        commandId: String,
    ): AcpSubmitReceipt {
        require(parts.isNotEmpty()) { "Prompt must not be empty." }
        require(isAcpSubmitCommandId(commandId)) { "Invalid ACP submit command ID." }
        val payload = parts.toList()
        val fingerprint = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(
                AcpContractJson.encodeToString(ListSerializer(AcpPromptPart.serializer()), payload).encodeToByteArray(),
            ),
        )
        return sessionMutex(sessionId).withLock {
            val stored = requireStoredSession(sessionId)
            // Cancellation of the HTTP call cannot strand a durable admission before dispatch is handed off.
            withContext(NonCancellable) {
                fun AcpSubmitCommand.matches(): AcpSubmitReceipt = if (this.fingerprint == fingerprint) receipt else
                    rejectedSubmit(sessionId, commandId, AcpSubmitReason.CommandIdReused)

                submitLedger.get(sessionId, commandId)?.let {
                    return@withContext if (it.fingerprint == fingerprint) reconcileSubmitLocked(it).receipt else it.matches()
                }
                val pending = submitLedger.pending(sessionId).map { reconcileSubmitLocked(it) }.filter { it.pending }
                val snap = hotState.getSnapshot(sessionId)
                val online = stored.isOnline(envProvider.resolveEnvironmentById(stored.environmentId))
                val running = snap?.state as? AcpSessionStateValue.Running
                val gw = attachedGateway(stored)
                val asks = store.readAskLedger(sessionId, resolveContinuations = true)
                val queued = snap?.state == AcpSessionStateValue.Attaching ||
                    asks.pending != null || asks.continuations.isNotEmpty() ||
                    (running == null && pending.any { it.receipt.disposition == AcpSubmitDisposition.Direct })
                val reason = when {
                    pending.any { it.handoff } || running?.phase == AcpRunningPhase.Cancelling -> AcpSubmitReason.Conflict
                    !online && !queued -> AcpSubmitReason.Offline
                    !queued && running != null && (gw == null || activeBuffers[sessionId]?.turnId != running.turnId) ->
                        AcpSubmitReason.Conflict
                    else -> null
                }
                val operationId = UUID.randomUUID().toString()
                val receipt = when {
                    reason != null -> rejectedSubmit(sessionId, commandId, reason)
                    queued -> AcpSubmitReceipt(sessionId, commandId, AcpSubmitDisposition.Queued, AcpSubmitStatus.Starting)
                    running != null -> AcpSubmitReceipt(
                        sessionId, commandId, AcpSubmitDisposition.StopAndSubmit, AcpSubmitStatus.WaitingOld,
                    )
                    else -> AcpSubmitReceipt(
                        sessionId, commandId, AcpSubmitDisposition.Direct, AcpSubmitStatus.Starting, turnId = operationId,
                    )
                }
                val now = System.currentTimeMillis()
                val fence = when (receipt.disposition) {
                    AcpSubmitDisposition.StopAndSubmit -> checkNotNull(gw).fence(checkNotNull(running).turnId)
                    AcpSubmitDisposition.Direct -> gw?.fence(operationId)
                    else -> null
                }
                val command = AcpSubmitCommand(
                    receipt, fingerprint, submitOwner, operationId, now + submitTimeoutMs,
                    parts = if (reason == null) payload else emptyList(),
                    oldFence = fence.takeIf { receipt.disposition == AcpSubmitDisposition.StopAndSubmit },
                    fence = fence, expiresAtMs = if (reason == null) null else now + SubmitRetentionMs,
                )
                if (!submitLedger.insert(command)) {
                    submitLedger.get(sessionId, commandId)?.let { return@withContext it.matches() }
                    // The persisted unique handoff slot is also a guard against conflicting writers.
                    val rejected = command.copy(
                        receipt = rejectedSubmit(sessionId, commandId, AcpSubmitReason.Conflict),
                        oldFence = null, fence = null, parts = emptyList(), expiresAtMs = now + SubmitRetentionMs,
                    )
                    if (submitLedger.insert(rejected)) return@withContext rejected.receipt
                    return@withContext checkNotNull(submitLedger.get(sessionId, commandId)).matches()
                }
                when (receipt.disposition) {
                    AcpSubmitDisposition.Rejected -> receipt
                    AcpSubmitDisposition.Queued -> enqueueSubmitLocked(stored, command).receipt
                    AcpSubmitDisposition.StopAndSubmit -> {
                        scheduleSubmitDeadline(command)
                        scope.launch { cancelForHandoff(stored, command) }
                        // Also makes the durable handoff visible to watchers before cancel is written.
                        publishCurrentState(sessionId)
                        receipt
                    }
                    AcpSubmitDisposition.Direct -> {
                        scheduleSubmitDeadline(command)
                        if (gw != null) startSubmitLocked(stored, command, gw).receipt else {
                            scope.launch { attachAndStartSubmit(stored, command) }
                            receipt
                        }
                    }
                }
            }
        }
    }

    public suspend fun getSubmitReceipt(sessionId: AcpSessionId, commandId: String): AcpSubmitReceipt? {
        require(isAcpSubmitCommandId(commandId)) { "Invalid ACP submit command ID." }
        return sessionMutex(sessionId).withLock {
            requireStoredSession(sessionId)
            submitLedger.get(sessionId, commandId)?.let { reconcileSubmitLocked(it).receipt }
        }
    }

    /** Latest accepted handoff, even after it settles; ordinary submissions do not replace it. */
    public suspend fun getLatestHandoff(sessionId: AcpSessionId): AcpSubmitReceipt? = sessionMutex(sessionId).withLock {
        requireStoredSession(sessionId)
        submitLedger.latestHandoff(sessionId)?.let { reconcileSubmitLocked(it).receipt }
    }

    private fun rejectedSubmit(sid: AcpSessionId, id: String, reason: AcpSubmitReason): AcpSubmitReceipt =
        AcpSubmitReceipt(sid, id, AcpSubmitDisposition.Rejected, AcpSubmitStatus.Rejected, reason = reason)

    private fun EnvGateway.fence(turnId: String): AcpSubmitFence = AcpSubmitFence(turnId, bridgeId, generation)

    private suspend fun updateSubmitLocked(expected: AcpSubmitCommand, next: AcpSubmitCommand): AcpSubmitCommand? {
        val revised = next.copy(revision = expected.revision + 1)
        return revised.takeIf { submitLedger.advance(expected, it) }
    }

    private suspend fun finishSubmitLocked(
        command: AcpSubmitCommand,
        status: AcpSubmitStatus,
        reason: AcpSubmitReason? = null,
    ): AcpSubmitCommand {
        if (!command.pending) return command
        val receipt = command.receipt
        val next = command.copy(
            receipt = receipt.copy(
                status = status, reason = reason,
                turnId = receipt.turnId.takeIf { status == AcpSubmitStatus.Started || status == AcpSubmitStatus.DeliveryUnknown },
            ),
            parts = emptyList(), expiresAtMs = System.currentTimeMillis() + SubmitRetentionMs,
        )
        val updated = updateSubmitLocked(command, next) ?: return checkNotNull(submitLedger.get(receipt.sessionId, receipt.commandId))
        catalogChanged()
        return updated
    }

    private suspend fun settleSubmitLocked(command: AcpSubmitCommand, reason: AcpSubmitReason): AcpSubmitCommand = when {
        !command.pending -> command
        command.dispatchGranted && command.receipt.disposition == AcpSubmitDisposition.Queued &&
            hotState.settleSubmitEnqueue(command.receipt.sessionId, command.operationId) ->
            finishSubmitLocked(command, AcpSubmitStatus.Queued)
        command.dispatchGranted -> finishSubmitLocked(command, AcpSubmitStatus.DeliveryUnknown, reason)
        else -> finishSubmitLocked(command, AcpSubmitStatus.NotSent, reason)
    }

    private suspend fun reconcileSubmitLocked(command: AcpSubmitCommand): AcpSubmitCommand = when {
        !command.pending -> command
        command.owner != submitOwner -> settleSubmitLocked(command, AcpSubmitReason.Disconnected)
        System.currentTimeMillis() >= command.deadlineMs -> settleSubmitLocked(command, AcpSubmitReason.Timeout)
        else -> command
    }

    private suspend fun enqueueSubmitLocked(stored: StoredAcpSession, command: AcpSubmitCommand): AcpSubmitCommand {
        val sid = stored.sessionId
        if (System.currentTimeMillis() >= command.deadlineMs) return settleSubmitLocked(command, AcpSubmitReason.Timeout)
        val granted = updateSubmitLocked(command, command.copy(dispatchGranted = true))
            ?: return checkNotNull(submitLedger.get(sid, command.receipt.commandId))
        val receipt = try {
            val queued = hotState.enqueueSubmitPrompt(
                sid, QueuedAcpPrompt(command.operationId, command.parts, System.currentTimeMillis()), command.deadlineMs,
            )
            if (queued) finishSubmitLocked(granted, AcpSubmitStatus.Queued)
            else finishSubmitLocked(granted, AcpSubmitStatus.NotSent, AcpSubmitReason.Timeout)
        } catch (failure: Exception) {
            AcpServiceLogger.warn(failure) { "Could not confirm ACP FIFO insertion for session ${sid.value}." }
            settleSubmitLocked(granted, AcpSubmitReason.SendFailed)
        }
        publishCurrentState(sid)
        return receipt
    }

    private fun scheduleSubmitDeadline(command: AcpSubmitCommand) {
        scope.launch {
            delay(submitTimeoutMs)
            val (sid, id) = command.receipt
            sessionMutex(sid).withLock {
                val current = submitLedger.get(sid, id) ?: return@withLock
                if (current.pending && current.operationId == command.operationId) {
                    settleSubmitLocked(current, AcpSubmitReason.Timeout)
                    publishCurrentState(sid)
                }
            }
        }
    }

    private suspend fun attachAndStartSubmit(stored: StoredAcpSession, initial: AcpSubmitCommand) {
        val sid = stored.sessionId
        val attached = try {
            withTimeoutOrNull(submitTimeoutMs) { attachSession(stored, drainQueue = false); true } ?: false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        sessionMutex(sid).withLock {
            val command = submitLedger.get(sid, initial.receipt.commandId)?.takeIf { it.operationId == initial.operationId }
                ?.let { reconcileSubmitLocked(it) } ?: return@withLock
            val gw = if (attached) attachedGateway(stored) else null
            if (command.pending) {
                val asks = store.readAskLedger(sid, resolveContinuations = true)
                when {
                    gw == null -> settleSubmitLocked(command, AcpSubmitReason.AttachFailed)
                    asks.pending != null || asks.continuations.isNotEmpty() -> settleSubmitLocked(command, AcpSubmitReason.AskPending)
                    resolveEffectiveState(sid) != AcpSessionStateValue.Idle -> settleSubmitLocked(command, AcpSubmitReason.Conflict)
                    else -> startSubmitLocked(stored, command, gw)
                }
            }
            drainQueuedLocked(stored)
        }
    }

    private suspend fun startSubmitLocked(
        stored: StoredAcpSession,
        command: AcpSubmitCommand,
        gw: EnvGateway,
    ): AcpSubmitCommand {
        val live = reconcileSubmitLocked(command)
        if (!live.pending) return live
        val turnId = checkNotNull(live.receipt.turnId)
        if (live.fence != null && live.fence != gw.fence(turnId)) {
            return settleSubmitLocked(live, AcpSubmitReason.Disconnected)
        }
        val fenced = if (live.fence != null) live else
            updateSubmitLocked(live, live.copy(fence = gw.fence(turnId)))
                ?: return checkNotNull(submitLedger.get(stored.sessionId, live.receipt.commandId))
        return try {
            startTurnLocked(stored, fenced.parts, turnId = turnId, submitCommandId = fenced.receipt.commandId)
            fenced
        } catch (failure: Exception) {
            AcpServiceLogger.warn(failure) { "Could not start ACP submission for session ${stored.sessionId.value}." }
            settleSubmitLocked(fenced, AcpSubmitReason.SendFailed)
        }
    }

    private suspend fun cancelForHandoff(stored: StoredAcpSession, initial: AcpSubmitCommand) {
        val sid = stored.sessionId
        sessionMutex(sid).withLock {
            val command = submitLedger.get(sid, initial.receipt.commandId)?.takeIf { it.operationId == initial.operationId }
                ?.let { reconcileSubmitLocked(it) } ?: return@withLock
            if (command.receipt.status != AcpSubmitStatus.WaitingOld) return@withLock
            val fence = checkNotNull(command.oldFence)
            val gw = attachedGateway(stored)
            val snap = runningSnapshot(sid, fence.turnId)
            val buffer = activeBuffers[sid]?.takeIf { it.turnId == fence.turnId }
            if (gw == null || gw.fence(fence.turnId) != fence || snap == null || buffer == null) {
                settleSubmitLocked(command, AcpSubmitReason.Disconnected)
                return@withLock
            }
            requestTurnCancelLocked(stored, snap, gw, buffer, clearQueue = false, command = command)
        }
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
                !stored.isOnline(envProvider.resolveEnvironmentById(stored.environmentId)) -> "Target ACP environment is offline."
                attachedGateway(stored) != null -> {
                    if (hotState.enqueueSchedulePrompt(sessionId, receiptKey, prompt)) {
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
                recordBroadcast.tryEmit(sessionId to record.toEventRecord())
                failureEvent = AcpStopEvent.TurnFailed(sessionId, prompt.messageId, reason)
                val snap = hotState.getSnapshot(sessionId)
                if (snap == null) catalogChanged() else commitState(sessionId, snap.copy(latestSeq = record.commitIndex))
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

    override suspend fun stopSession(sessionId: AcpSessionId): AcpSessionStateValue {
        val stored = store.getSession(sessionId)
            ?: throw NoSuchElementException("ACP session ${sessionId.value} not found.")
        return sessionMutex(sessionId).withLock {
            val snap = hotState.getSnapshot(sessionId)
            val state = snap?.state ?: AcpSessionStateValue.Detached(AcpDetachReason.NeverAttached)
            for (command in submitLedger.pending(sessionId)) {
                if (command.receipt.status == AcpSubmitStatus.WaitingOld ||
                    (command.receipt.status == AcpSubmitStatus.Starting && !command.dispatchGranted)
                ) settleSubmitLocked(command, AcpSubmitReason.ExplicitStop)
            }
            if (state !is AcpSessionStateValue.Running) {
                lastAutoResumeSeq[sessionId] = store.latestSeq(sessionId)
                if (snap == null) {
                    hotState.clearQueue(sessionId)
                    catalogChanged()
                } else {
                    commitState(sessionId, snap, clearQueue = true)
                }
                return@withLock state
            }
            val runningSnap = checkNotNull(snap)
            val gw = attachedGateway(stored)
            val buffer = activeBuffers[sessionId]?.takeIf { it.turnId == state.turnId }
            if (gw == null || buffer == null) {
                val cancelling = state.copy(phase = AcpRunningPhase.Cancelling)
                commitState(sessionId, runningSnap.copy(state = cancelling), clearQueue = true)
                return@withLock cancelling
            }
            requestTurnCancelLocked(stored, runningSnap, gw, buffer, clearQueue = true)
        }
    }

    private suspend fun requestTurnCancelLocked(
        stored: StoredAcpSession,
        snap: AcpHotSnapshot,
        gw: EnvGateway,
        buffer: ActiveTurnBuffer,
        clearQueue: Boolean,
        command: AcpSubmitCommand? = null,
    ): AcpSessionStateValue.Running {
        val sid = stored.sessionId
        val running = snap.state as AcpSessionStateValue.Running
        val awaiting = buffer.awaitingResponse
        if (awaiting?.invoke() == false) {
            if (clearQueue) commitState(sid, snap, clearQueue = true)
            return running // The terminal RPC response won. Keep its actual stop reason.
        }
        if (command != null && System.currentTimeMillis() >= command.deadlineMs) {
            settleSubmitLocked(command, AcpSubmitReason.Timeout)
            return running
        }
        val cancelling = running.copy(phase = AcpRunningPhase.Cancelling)
        commitState(sid, snap.copy(state = cancelling), clearQueue = clearQueue)
        val remaining = command?.let { it.deadlineMs - System.currentTimeMillis() } ?: BridgeCancelWriteTimeoutMs
        if (remaining <= 0L && command != null) {
            settleSubmitLocked(command, AcpSubmitReason.Timeout)
            commitState(sid, snap)
            return running
        }
        if (awaiting == null) {
            buffer.sealed = true
        } else if (!buffer.cancelGranted && awaiting() && gatewayIsCurrent(stored, gw)) {
            buffer.cancelGranted = true
            val failure = try {
                val sent = withTimeoutOrNull(minOf(remaining, BridgeCancelWriteTimeoutMs)) {
                    gw.bridge.cancel(stored.externalSessionId)
                    true
                }
                if (sent == true) null else AcpSubmitReason.Timeout
            } catch (cancelled: CancellationException) {
                closeGateway(sid, gw.bridgeId)
                throw cancelled
            } catch (failure: Exception) {
                AcpServiceLogger.debug(failure) { "Could not write ACP cancel for session ${sid.value}." }
                AcpSubmitReason.SendFailed
            }
            if (failure != null) {
                // A partially written notification poisons this bridge; never reuse it for a new prompt.
                closeGateway(sid, gw.bridgeId)
                command?.let { settleSubmitLocked(it, failure) }
            }
        }
        return cancelling
    }

    public suspend fun keepSessionAlive(sessionId: AcpSessionId) {
        val stored = store.getSession(sessionId)
            ?: throw NoSuchElementException("ACP session ${sessionId.value} not found.")
        val online = stored.isOnline(envProvider.resolveEnvironmentById(stored.environmentId))
        if (!online) return
        val shouldPrewarm = sessionMutex(sessionId).withLock {
            if (store.getSession(sessionId) == null) {
                throw NoSuchElementException("ACP session ${sessionId.value} not found.")
            }
            val snap = hotState.getSnapshot(sessionId)
            val state = snap?.state ?: AcpSessionStateValue.Detached(AcpDetachReason.NeverAttached)
            when (state) {
                is AcpSessionStateValue.Running, AcpSessionStateValue.Attaching -> false
                is AcpSessionStateValue.Idle, is AcpSessionStateValue.AwaitingAnswer -> {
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

    public fun streamSession(sessionId: AcpSessionId, afterSeq: Int? = null): Flow<AcpSessionStreamEvent> = channelFlow {
        val snapshotSent = CompletableDeferred<Unit>()
        val pubJob = launch {
            hotState.subscribe(sessionId).collect { signal ->
                snapshotSent.await()
                val stored = store.getSession(sessionId) ?: return@collect
                val env = envProvider.resolveEnvironmentById(stored.environmentId)
                val online = stored.isOnline(env)
                val pendingInputs = hotState.pendingInputs(sessionId)
                val pendingAsk = store.deriveTailAwaitingAnswer(sessionId)
                send(
                    AcpSessionStreamEvent.StateChanged(
                        state = projectState(signal.state, online, pendingAsk),
                        online = online,
                        latestSeq = signal.latestSeq,
                        pendingInputCount = pendingInputs.size,
                        configOptions = filterVisibleConfigOptions(stored.lastConfig, isAgyCommand(stored.clientCommand)),
                        usage = stored.lastUsage,
                        title = stored.title,
                        pendingAsk = pendingAsk,
                        pendingInputs = pendingInputs,
                    ),
                )
            }
        }
        val recJob = launch {
            recordBroadcast.collect { (sid, record) ->
                if (sid == sessionId) {
                    snapshotSent.await()
                    send(AcpSessionStreamEvent.RecordAppended(record))
                }
            }
        }
        try {
            val stored = store.getSession(sessionId)
            if (stored != null) {
                send(AcpSessionStreamEvent.Snapshot(toSummary(stored)))
            }
            snapshotSent.complete(Unit)
            if (afterSeq != null) {
                val page = store.readEvents(sessionId, afterSeq = afterSeq, limit = 500, view = AcpReadView.Full)
                for (rec in page.records) {
                    send(AcpSessionStreamEvent.RecordAppended(rec))
                }
            }
            pubJob.join()
        } finally {
            pubJob.cancel()
            recJob.cancel()
        }
    }

    // --- WSS Disconnect Notification from EnvironmentConnectionHub ---

    public fun onEnvironmentConnected(environmentId: String) {
        catalogChanged()
        if (enableWatchdog) scope.launch { sweepSafely(environmentId) }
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
                settleBridgeSubmitsLocked(sid, snap)
                idleReapJobs.remove(sid)?.cancel()
                val running = snap.state as? AcpSessionStateValue.Running
                if (running != null) {
                    activeTurnJobs[sid]?.cancel(CancellationException("Environment disconnected"))
                    val buffer = activeBuffers[sid]?.takeIf { it.turnId == running.turnId }
                    if (buffer != null) flushText(sid, buffer)
                    stopped = clearZombieLocked(
                        stored, snap, running, "Environment disconnected", autoContinuation = buffer?.autoContinuation == true,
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
        if (!stored.isOnline(env)) {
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
                    gw.bridge.isOpen && stored.isOnline(envProvider.resolveEnvironmentById(stored.environmentId))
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
        queued: Boolean = false,
        autoContinuation: Boolean = false,
        answerAskId: Int? = null,
        turnId: String = UUID.randomUUID().toString(),
        submitCommandId: String? = null,
    ): AcpSessionStateValue.Running {
        val sid = stored.sessionId
        val gw = attachedGateway(stored) ?: error("ACP session is not attached.")
        check(hotState.acquireTurnLease(sid, turnId, TurnLeaseTtlMs)) { "ACP session already has a live turn lease." }
        val runningState = AcpSessionStateValue.Running(turnId = turnId, phase = AcpRunningPhase.Started)
        try {
            idleReapJobs.remove(sid)?.cancel()
            val userPayload = buildJsonObject {
                val displayParts = if (answerAskId == null) parts else listOf(AcpPromptPart.Text("[Answer to ask #$answerAskId]"))
                put("parts", AcpContractJson.encodeToJsonElement(ListSerializer(AcpPromptPart.serializer()), displayParts))
                if (answerAskId != null) put(AnswerAskIdField, answerAskId)
                if (submitCommandId != null) put(SubmitCommandField, submitCommandId)
            }.toString()
            val userRec = appendRecord(sid, AcpCommitType.UserMessage, userPayload)
            if (autoContinuation) lastAutoResumeSeq[sid] = userRec.commitIndex
            if (queued) hotState.popNextPrompt(sid) // The input is now durable in the turn log.
            commitState(sid, AcpHotSnapshot(runningState, userRec.commitIndex, stored.environmentId, gw.generation, gw.bridgeId))
            val buffer = ActiveTurnBuffer(turnId, autoContinuation, submitCommandId = submitCommandId)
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
        if (snap == null || snap.bridgeId != gw.bridgeId || snap.generation != gw.generation || !gatewayIsCurrent(stored, gw)) {
            error("ACP bridge changed before the prompt write.")
        }
        val command = buffer.submitCommandId?.let { submitLedger.get(sid, it) }?.let { reconcileSubmitLocked(it) }
        if (buffer.sealed || (buffer.submitCommandId != null && command?.pending != true)) {
            command?.let { settleSubmitLocked(it, AcpSubmitReason.ExplicitStop) }
            return false
        }
        // If the old prompt is still local, the durable handoff can seal it even if its cancel worker has not run yet.
        val waiting = submitLedger.pending(sid).firstOrNull {
            it.receipt.status == AcpSubmitStatus.WaitingOld && it.oldFence == gw.fence(buffer.turnId)
        }?.let { reconcileSubmitLocked(it) }?.takeIf { it.pending }
        if (waiting != null) {
            buffer.sealed = true
            val running = snap.state as AcpSessionStateValue.Running
            commitState(sid, snap.copy(state = running.copy(phase = AcpRunningPhase.Cancelling)))
            command?.let { settleSubmitLocked(it, AcpSubmitReason.Conflict) }
            return false
        }
        val granted = command?.let {
            check(it.fence == gw.fence(buffer.turnId) && !it.dispatchGranted) { "ACP prompt dispatch fence changed." }
            updateSubmitLocked(it, it.copy(dispatchGranted = true)) ?: return false
        }
        val remaining = granted?.let { it.deadlineMs - System.currentTimeMillis() } ?: BridgePromptWriteTimeoutMs
        if (remaining <= 0L || !gatewayIsCurrent(stored, gw)) {
            // A persisted grant exists, but this writer can still prove it did not call the transport.
            granted?.let {
                finishSubmitLocked(it, AcpSubmitStatus.NotSent, if (remaining <= 0L) AcpSubmitReason.Timeout else AcpSubmitReason.Disconnected)
            }
            return false
        }
        try {
            check(withTimeoutOrNull(minOf(remaining, BridgePromptWriteTimeoutMs)) { send(); true } == true) {
                "ACP prompt transport write timed out."
            }
            buffer.awaitingResponse = awaiting
            granted?.let { finishSubmitLocked(it, AcpSubmitStatus.Started) }
            if (granted != null) publishCurrentState(sid)
        } catch (failure: Exception) {
            // The transport can have written a prefix or the entire RPC before throwing.
            closeGateway(sid, gw.bridgeId)
            throw failure
        }
        return true
    }

    private suspend fun completeHandoffLocked(stored: StoredAcpSession, gw: EnvGateway, buffer: ActiveTurnBuffer) {
        val sid = stored.sessionId
        val command = submitLedger.pending(sid).firstOrNull {
            it.receipt.status == AcpSubmitStatus.WaitingOld && it.oldFence == gw.fence(buffer.turnId)
        }?.let { reconcileSubmitLocked(it) }?.takeIf { it.pending } ?: return
        if (!gatewayIsCurrent(stored, gw) || attachedGateway(stored) !== gw) {
            settleSubmitLocked(command, AcpSubmitReason.Disconnected)
            return
        }
        if (buffer.textCleanupFailed) {
            settleSubmitLocked(command, AcpSubmitReason.SendFailed)
            return
        }
        val asks = store.readAskLedger(sid, resolveContinuations = true)
        if (asks.pending != null || asks.continuations.isNotEmpty()) {
            settleSubmitLocked(command, AcpSubmitReason.AskPending)
            return
        }
        val newTurnId = command.operationId
        val claimed = updateSubmitLocked(command, command.copy(
            receipt = command.receipt.copy(status = AcpSubmitStatus.Starting, turnId = newTurnId),
            fence = gw.fence(newTurnId),
        )) ?: return
        startSubmitLocked(stored, claimed, gw)
    }

    private suspend fun settleBridgeSubmitsLocked(sid: AcpSessionId, snap: AcpHotSnapshot) {
        for (command in submitLedger.pending(sid)) {
            if (command.fence?.let { it.bridgeId == snap.bridgeId && it.generation == snap.generation } == true) {
                settleSubmitLocked(command, AcpSubmitReason.Disconnected)
            }
        }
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
                val terminal = appendRecord(sid, AcpCommitType.TurnFinished, result.rawResultJson)
                val usage = buffer.latestUsage ?: result.usage
                if (usage != null) store.updateSessionSnapshots(sid, lastUsage = usage)
                val pending = store.deriveTailAwaitingAnswer(sid)
                val next = awaitingOrIdle(pending)
                val event = when {
                    result.stopReason == "cancelled" -> AcpStopEvent.TurnCancelled(sid, turnId)
                    pending != null -> AcpStopEvent.AwaitingAnswer(sid, turnId, pending.legacyQuestions())
                    else -> AcpStopEvent.TurnCompleted(sid, turnId, result.stopReason, buffer.lastAssistantText, usage)
                }
                hotState.releaseTurnLease(sid, turnId)
                commitState(sid, snap.copy(state = next, latestSeq = terminal.commitIndex))
                stopped = StoppedTurn(event, hotState.drainWaiters(sid))
                activeBuffers.remove(sid, buffer)
                activeTurnJobs.remove(sid, job)
                localCleanupComplete = true
                // No putative Idle consumer can pass this gate until local cleanup and handoff claim finish.
                completeHandoffLocked(stored, gw, buffer)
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
                        stored, snap, running, ex.message ?: "ACP turn failed",
                        interrupted = interrupted, autoContinuation = buffer.autoContinuation,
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
                            hotState.releaseTurnLease(sid, turnId)
                        }
                    }
                }
                if (scope.isActive) stopped?.let { publishStop(it) }
            }
        }
        if (stopped?.event?.let { it !is AcpStopEvent.TurnFailed } == true) {
            sessionMutex(sid).withLock { drainQueuedLocked(stored) }
        }
    }

    private suspend fun handleBridgeUpdate(sid: AcpSessionId, bridgeId: String, update: AcpV1SessionUpdate) {
        val gw = gateways[sid] ?: return
        if (gw.bridgeId != bridgeId || gw.externalSessionId != update.externalSessionId) return
        if (activeBuffers[sid] == null) return
        val ask = sessionMutex(sid).withLock {
            val buffer = activeBuffers[sid] ?: return
            val snap = runningSnapshot(sid, buffer.turnId)?.takeIf { it.bridgeId == bridgeId } ?: return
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
                    buffer.messageBuf.append(text)
                    val key = buffer.activeTextKey ?: newTextKey().also { buffer.activeTextKey = it }
                    hotState.appendActiveText(key, text)
                }
            }
            "tool_call", "tool_call_update" -> {
                val callId = obj.stringField("toolCallId") ?: return null
                appended = flushText(sid, buffer)
                val merged = JsonObject(buffer.toolCalls[callId].orEmpty() + obj)
                buffer.toolCalls[callId] = merged
                val name = merged.stringField("name")
                val status = merged.stringField("status")
                if (name == "ask_question" && status == "pending" && callId !in buffer.normalizedAskCalls) {
                    val args = merged.nativeAskArgs()
                    if (args != null) {
                        createdAsk = createAskLocked(sid, args, AcpAskUserSource.AcpNative, waitForAnswer = false, snap = snap)
                        buffer.normalizedAskCalls.add(callId)
                        appended = true
                    }
                }
                activeTools = buffer.toolCalls.mapNotNull { (id, tool) ->
                    if (id in buffer.normalizedAskCalls ||
                        (tool.stringField("name") == "ask_question" && tool.stringField("status") == "pending")
                    ) return@mapNotNull null
                    val toolStatus = tool.stringField("status")?.takeIf { it in ActiveToolStatuses } ?: return@mapNotNull null
                    AcpActiveToolCall(
                        id, tool.stringField("title") ?: tool.stringField("name") ?: id, toolStatus, tool.stringField("kind"),
                        (tool.stringField("inputSummary") ?: tool.stringField("rawInput") ?: tool["rawInput"]?.toString())
                            ?.take(512),
                    )
                }
                if (callId !in buffer.normalizedAskCalls && (status == "completed" || status == "failed")) {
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
                val stored = store.getSession(sid)
                val opts = filterVisibleConfigOptions(
                    AcpV1Bridge.parseConfigOptions(obj["configOptions"] as? JsonArray),
                    isAgyCommand(stored?.clientCommand),
                )
                if (opts.isNotEmpty() && opts != stored?.lastConfig) {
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
    private data class RecoveryIntent(val interruptedSeq: Int?)

    private suspend fun appendRecord(sid: AcpSessionId, type: AcpCommitType, payload: String): AcpCommitRecord =
        store.appendCommit(sid, type, payload).also { recordBroadcast.tryEmit(sid to it.toEventRecord()) }

    private suspend fun runningSnapshot(sid: AcpSessionId, turnId: String): AcpHotSnapshot? =
        hotState.getSnapshot(sid)?.takeIf { (it.state as? AcpSessionStateValue.Running)?.turnId == turnId }

    private fun AcpHotSnapshot.detached(
        seq: Int, reason: AcpDetachReason = AcpDetachReason.Disconnected,
    ): AcpHotSnapshot = copy(state = AcpSessionStateValue.Detached(reason), latestSeq = seq, bridgeId = null)

    private suspend fun clearZombieLocked(
        stored: StoredAcpSession,
        snap: AcpHotSnapshot,
        running: AcpSessionStateValue.Running,
        message: String,
        interrupted: Boolean = true,
        autoContinuation: Boolean = false,
    ): StoppedTurn {
        val sid = stored.sessionId
        snap.bridgeId?.let { closeGateway(sid, it) }
        settleBridgeSubmitsLocked(sid, snap)
        val terminal = appendRecord(sid, AcpCommitType.Error, buildJsonObject {
            put("message", message)
            if (interrupted && running.phase != AcpRunningPhase.Cancelling) put("interrupted", true)
        }.toString())
        // A failed continuation writes its own UserMessage and diagnostics. Do not retry those records.
        if (autoContinuation) lastAutoResumeSeq[sid] = terminal.commitIndex
        clearTextKeys(running.activeThoughtKey, running.activeTextKey)
        hotState.releaseTurnLease(sid, running.turnId)
        commitState(sid, snap.detached(terminal.commitIndex))
        return StoppedTurn(AcpStopEvent.TurnFailed(sid, running.turnId, message), hotState.drainWaiters(sid))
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
        if (activeBuffers[sid] != null || submitLedger.pending(sid).any { reconcileSubmitLocked(it).pending }) return
        val state = resolveEffectiveState(sid)
        if ((state != AcpSessionStateValue.Idle && state !is AcpSessionStateValue.AwaitingAnswer) ||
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
        val queued = hotState.peekNextPrompt(sid) ?: return
        startTurnLocked(stored, queued.parts, queued = true)
    }

    private suspend fun resumeAfterAnswer(sid: AcpSessionId) {
        try {
            val stored = sessionMutex(sid).withLock {
                val stored = store.getSession(sid) ?: return
                if (!stored.isOnline(envProvider.resolveEnvironmentById(stored.environmentId))) return
                when (resolveEffectiveState(sid)) {
                    is AcpSessionStateValue.Running, AcpSessionStateValue.Attaching -> return
                    else -> Unit
                }
                if (attachedGateway(stored) != null) {
                    drainQueuedLocked(stored)
                    return
                }
                val asks = store.readAskLedger(sid, resolveContinuations = true)
                if (asks.continuations.isEmpty() && (asks.pending != null || hotState.queueSize(sid) == 0)) return
                stored
            }
            attachSession(stored)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AcpServiceLogger.warn(failure) { "Could not resume ACP session ${sid.value} after an answer; delivery stays pending." }
        }
    }

    private suspend fun sweepSafely(environmentId: String? = null) {
        try {
            val now = System.currentTimeMillis()
            if (environmentId == null) submitLedger.purgeExpired(now)
            val expired = hotState.listExpiredTurnLeases(now).toSet()
            val online = envProvider.listAcpEnvironments()
                .filter { it.online && (environmentId == null || it.environmentId == environmentId) }
                .associateBy { it.environmentId }
            val candidates = online.values.flatMap { env ->
                store.listSessions(environmentId = env.environmentId, includeArchived = true)
                    .filter { it.isOnline(env) }.map { it.sessionId }
            }
            for (sid in (expired + candidates + submitLedger.pendingSessions())) {
                if (!recovering.add(sid)) continue
                scope.launch {
                    try {
                        recoverSession(sid, expiredAt = now.takeIf { sid in expired })
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        AcpServiceLogger.warn(failure) { "ACP recovery failed for session ${sid.value}." }
                    } finally {
                        recovering.remove(sid)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AcpServiceLogger.warn(failure) { "ACP watchdog sweep failed." }
        }
    }

    private suspend fun recoverSession(sid: AcpSessionId, expiredAt: Long?) {
        var stopped: StoppedTurn? = null
        val intent = sessionMutex(sid).withLock {
            val expired = expiredAt != null && hotState.removeExpiredTurnLease(sid, expiredAt)
            val stored = store.getSession(sid) ?: return
            val pendingSubmit = submitLedger.pending(sid).any { reconcileSubmitLocked(it).pending }
            val online = stored.isOnline(envProvider.resolveEnvironmentById(stored.environmentId))
            val snap = hotState.getSnapshot(sid)
            val running = snap?.state as? AcpSessionStateValue.Running
            val job = activeTurnJobs[sid]
            if (running != null) {
                if (job != null && !job.isCompleted) {
                    if (expired) job.cancel(CancellationException("ACP turn lease expired."))
                    return
                }
                if (expired || online) stopped = clearZombieLocked(stored, snap, running, "ACP turn was interrupted.")
            }
            if (pendingSubmit || activeBuffers[sid] != null) return@withLock null
            if (!online || attachWaiters.containsKey(sid)) return@withLock null
            val state = resolveEffectiveState(sid)
            if (state is AcpSessionStateValue.Running) return@withLock null
            if (state == AcpSessionStateValue.Attaching && attachedGateway(stored) != null) return@withLock null
            val asks = store.readAskLedger(sid, resolveContinuations = true)
            if (asks.continuations.isNotEmpty()) return@withLock RecoveryIntent(interruptedSeq = null)
            if (asks.pending != null) return@withLock null
            val seq = store.latestSeq(sid)
            if (seq >= 0 && lastAutoResumeSeq[sid] != seq && store.deriveTailInterrupted(sid)) {
                lastAutoResumeSeq[sid] = seq
                val current = hotState.getSnapshot(sid)
                if (current != null && current.state !is AcpSessionStateValue.Detached) {
                    closeGateway(sid)
                    commitState(sid, current.detached(seq))
                }
                RecoveryIntent(interruptedSeq = seq)
            } else if (hotState.queueSize(sid) != 0) {
                RecoveryIntent(interruptedSeq = null)
            } else {
                null
            }
        }
        stopped?.let { publishStop(it) }
        if (intent == null) return
        val stored = store.getSession(sid) ?: return
        attachSession(stored, drainQueue = false)
        sessionMutex(sid).withLock {
            val interruptedSeq = intent.interruptedSeq
            if (interruptedSeq == null) {
                drainQueuedLocked(stored)
            } else if (resolveEffectiveState(sid) == AcpSessionStateValue.Idle && store.latestSeq(sid) == interruptedSeq &&
                activeBuffers[sid] == null && submitLedger.pending(sid).none { reconcileSubmitLocked(it).pending }
            ) {
                startTurnLocked(stored, listOf(AcpPromptPart.Text(ContinuationPrompt)), autoContinuation = true)
            }
        }
    }

    private fun StoredAcpSession.isOnline(env: AcpEnvironmentDescriptor?): Boolean =
        env?.online == true && (clientConfigId != null || env.agyAcp)

    private suspend fun attachedGateway(stored: StoredAcpSession): EnvGateway? {
        val snap = hotState.getSnapshot(stored.sessionId) ?: return null
        return gateways[stored.sessionId]?.takeIf { it.bridgeId == snap.bridgeId && it.generation == snap.generation && gatewayIsCurrent(stored, it) }
    }

    private fun gatewayIsCurrent(stored: StoredAcpSession, gw: EnvGateway): Boolean {
        val env = envProvider.resolveEnvironmentById(stored.environmentId)
        return gateways[stored.sessionId] === gw && gw.bridge.isOpen && stored.isOnline(env) &&
            (env?.generation == null || env.generation == gw.generation)
    }

    private fun closeGateway(sid: AcpSessionId, bridgeId: String? = null) {
        val gw = gateways[sid] ?: return
        if ((bridgeId == null || gw.bridgeId == bridgeId) && gateways.remove(sid, gw)) gw.bridge.close()
    }

    private suspend fun openGateway(
        sid: AcpSessionId, environmentId: String, command: String?, args: List<String>,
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
                if ((state is AcpSessionStateValue.Idle || state is AcpSessionStateValue.AwaitingAnswer) &&
                    activeTurnJobs[sessionId]?.isActive != true && submitLedger.pending(sessionId).none { it.pending }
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
        val env = envProvider.resolveEnvironmentById(stored.environmentId)
        if (!stored.isOnline(env)) {
            return AcpSessionStateValue.Detached(AcpDetachReason.Disconnected)
        }
        return hotState.getSnapshot(sessionId)?.state ?: AcpSessionStateValue.Detached(AcpDetachReason.NeverAttached)
    }

    private suspend fun toSummary(stored: StoredAcpSession): AcpSessionSummary {
        val env = envProvider.resolveEnvironmentById(stored.environmentId)
        val online = stored.isOnline(env)
        val raw = hotState.getSnapshot(stored.sessionId)?.state ?: AcpSessionStateValue.Detached()
        val pendingInputs = hotState.pendingInputs(stored.sessionId)
        val latestSeq = store.latestSeq(stored.sessionId)
        val pendingAsk = if (latestSeq < 0) null else
            store.deriveTailAwaitingAnswerBatch(mapOf(stored.sessionId to latestSeq))[stored.sessionId]
        return sessionSummary(
            stored, env, online, raw, latestSeq, pendingInputs.size, pendingAsk, pendingInputs,
        )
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
    ): AcpSessionSummary =
        AcpSessionSummary(
            sessionId = stored.sessionId,
            provider = stored.provider,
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
        )

    private fun projectState(
        state: AcpSessionStateValue, online: Boolean, pendingAsk: AcpAskUserEntry?,
    ): AcpSessionStateValue = when {
        !online -> AcpSessionStateValue.Detached(AcpDetachReason.Disconnected)
        state is AcpSessionStateValue.Detached && pendingAsk != null -> awaitingOrIdle(pendingAsk)
        else -> state
    }
}
