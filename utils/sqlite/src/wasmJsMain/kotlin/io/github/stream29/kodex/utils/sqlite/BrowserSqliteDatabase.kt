@file:OptIn(ExperimentalWasmJsInterop::class, ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.utils.sqlite

import io.github.stream29.kodex.utils.browser.BrowserPageHideFlushRound
import io.github.stream29.kodex.utils.browser.BrowserSubscription
import io.github.stream29.kodex.utils.browser.abortBrowserController
import io.github.stream29.kodex.utils.browser.addBrowserEventListener
import io.github.stream29.kodex.utils.browser.beginBrowserPageHideFlushRound
import io.github.stream29.kodex.utils.browser.browserAbortSignal
import io.github.stream29.kodex.utils.browser.browserMonotonicNowMs
import io.github.stream29.kodex.utils.browser.createBrowserAbortController
import io.github.stream29.kodex.utils.browser.currentBrowserPageHideFlushRound
import io.github.stream29.kodex.utils.browser.ensureBrowserPageHideRoundLifecycle
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.JsArray
import kotlin.js.JsBoolean
import kotlin.js.Promise
import kotlin.js.toBoolean
import kotlin.js.toJsBoolean
import kotlin.js.toJsNumber
import kotlin.js.toJsString
import kotlin.js.unsafeCast
import kotlin.math.ceil
import kotlin.random.Random
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.w3c.dom.BroadcastChannel
import org.w3c.dom.ErrorEvent
import org.w3c.dom.Worker

public actual fun openSqliteDatabase(config: SqliteOpenConfig): SqliteDatabase = BrowserSqliteDatabase(config)

internal class BrowserSqliteDatabase(private val config: SqliteOpenConfig) : SqliteDatabase {
    private class ActiveSlot(val session: SqliteSession, val inFlight: MutableSet<CompletableDeferred<*>> = LinkedHashSet())
    private class DrainAttempt(val round: BrowserPageHideFlushRound, var timerId: Int? = null)

    private val execMutex = Mutex()
    private var closed: Boolean = false
    private var closeDeferred: CompletableDeferred<Unit>? = null
    private var slot: ActiveSlot? = null
    private var drain: DrainAttempt? = null
    private var expiredRoundEpoch: Long? = null
    private val closingTasks = LinkedHashSet<CompletableDeferred<Unit>>()
    private var pageHideSubscription: BrowserSubscription? = null
    private var pageShowSubscription: BrowserSubscription? = null

    override suspend fun exec(statements: List<SqlStatement>, transactional: Boolean): SqlBatchResult {
        check(!closed) { "SQLite database is closed." }
        return execMutex.withLock {
            check(!closed) { "SQLite database is closed." }
            val jsStatements = try {
                buildJsStatements(statements)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                throw SqliteIOException(failure.message ?: "SQLite statement encoding failed.", failure, true)
            }
            val round = if (config.flushOnPageHide) currentBrowserPageHideFlushRound() else null
            val late = round != null && !joinRound(round)
            var active = slot
            if (active == null) {
                var dead = false
                var created: SqliteSession? = null
                val session = try {
                    openSession(config) {
                        dead = true
                        if (created != null && slot?.session === created) slot = null
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    throw beforeDispatchFailure(null, failure.message).toSqliteException()
                }
                created = session
                if (dead) return@withLock awaitSubmission(session.exec(jsStatements, transactional), statements.size)
                active = ActiveSlot(session)
                slot = active
                attachPageListenersIfNeeded()
            }
            val submission = active.session.exec(jsStatements, transactional)
            active.inFlight.add(submission.deferred)
            submission.deferred.invokeOnCompletion {
                active.inFlight.remove(submission.deferred)
                if (late && !closed && slot === active && active.inFlight.isEmpty() &&
                    currentBrowserPageHideFlushRound()?.epoch == round.epoch
                ) {
                    detach(immediate = true, round = null)
                }
            }
            awaitSubmission(submission, statements.size)
        }
    }

    override suspend fun closeAsync() {
        withContext(NonCancellable) { (closeDeferred ?: startCloseAll()).await() }
    }

    private suspend fun awaitSubmission(submission: ExecSubmission, expectedStatementCount: Int): SqlBatchResult {
        val outcome = try {
            submission.deferred.await()
        } catch (cancelled: CancellationException) {
            submission.cancelBeforeDispatch()
            throw cancelled
        } catch (carrier: SqliteWorkerFailureCarrier) {
            throw carrier.failure.toSqliteException()
        } catch (failure: Throwable) {
            throw SqliteIOException(failure.message ?: "Browser SQLite execution failed.", failure, false)
        }
        val rowsByStatement = validateBatchResults(outcome.results, expectedStatementCount)
            ?: throw SqliteIOException.InvalidResult("Invalid SQLite batch response.", definitelyNotDispatched = false)
        return SqlBatchResult(rowsByStatement, if (outcome.persistent) SqliteDurability.Persistent else SqliteDurability.InMemory)
    }

    private fun attachPageListenersIfNeeded() {
        if (pageHideSubscription != null) return
        if (config.flushOnPageHide) ensureBrowserPageHideRoundLifecycle()
        pageHideSubscription = addBrowserEventListener(window, "pagehide") { onPageHide(it) }
        if (config.flushOnPageHide) pageShowSubscription = addBrowserEventListener(window, "pageshow", capture = true) { onPageShow() }
    }

    private fun detachPageListenersIfNeeded() {
        pageHideSubscription?.dispose(); pageHideSubscription = null
        pageShowSubscription?.dispose(); pageShowSubscription = null
    }

    private fun remainingMillis(round: BrowserPageHideFlushRound): Double =
        round.startedAtMillis + BROWSER_PAGE_HIDE_DRAIN_MILLIS - browserMonotonicNowMs()

    private fun cancelDrain() {
        val current = drain ?: return
        current.timerId?.let { window.clearTimeout(it) }
        current.timerId = null
        drain = null
    }

    private fun onPageShow() { cancelDrain(); expiredRoundEpoch = null }
    private fun ownsDrain(attempt: DrainAttempt): Boolean = drain === attempt && currentBrowserPageHideFlushRound()?.epoch == attempt.round.epoch

    private fun expire(round: BrowserPageHideFlushRound) {
        if (expiredRoundEpoch == round.epoch) return
        expiredRoundEpoch = round.epoch
        cancelDrain()
        detach(immediate = true, round = null)
    }

    private fun armDeadline(attempt: DrainAttempt) {
        if (!ownsDrain(attempt)) return
        val remaining = remainingMillis(attempt.round)
        if (remaining <= 0.0) expire(attempt.round)
        else attempt.timerId = setTimeoutMs(ceil(remaining).toInt().coerceAtLeast(1)) { attempt.timerId = null; armDeadline(attempt) }
    }

    private fun waitForDrain(attempt: DrainAttempt) {
        fun scheduleDrain() { Promise.resolve<JsAny?>(null).then<JsAny?> { drainStep(attempt, 0); null } }
        if (attempt.round.settled) scheduleDrain() else attempt.round.awaitSettled(::scheduleDrain)
    }

    private fun drainStep(attempt: DrainAttempt, roundIndex: Int) {
        if (!ownsDrain(attempt)) return
        if (remainingMillis(attempt.round) <= 0.0) { expire(attempt.round); return }
        val active = slot
        if (roundIndex >= BROWSER_PAGE_HIDE_MAX_DRAIN_ROUNDS || active == null || active.inFlight.isEmpty()) {
            cancelDrain()
            detach(immediate = false, round = null)
            return
        }
        onAllSettled(active.inFlight.toList()) { drainStep(attempt, roundIndex + 1) }
    }

    private fun joinRound(round: BrowserPageHideFlushRound): Boolean {
        if (drain != null && drain?.round?.epoch != round.epoch) cancelDrain()
        if (remainingMillis(round) <= 0.0) { expire(round); return false }
        if (drain == null) {
            val attempt = DrainAttempt(round)
            drain = attempt
            armDeadline(attempt)
            if (!ownsDrain(attempt)) return false
            waitForDrain(attempt)
        }
        return true
    }

    private fun onPageHide(event: JsAny) {
        if (!config.flushOnPageHide) { detach(immediate = true, round = null); return }
        val round = beginBrowserPageHideFlushRound(event)
        if (closed || currentBrowserPageHideFlushRound()?.epoch != round.epoch) return
        val active = slot
        if (round.settled && (active == null || active.inFlight.isEmpty())) {
            cancelDrain()
            detach(immediate = true, round = null)
        } else {
            joinRound(round)
        }
    }

    private fun closeSlot(active: ActiveSlot, immediate: Boolean, round: BrowserPageHideFlushRound?): CompletableDeferred<Unit> {
        if (round == null) return active.session.close(immediate)
        val remaining = remainingMillis(round)
        if (remaining <= 0.0 || active.inFlight.isEmpty()) return active.session.close(remaining <= 0.0)
        val done = CompletableDeferred<Unit>()
        var proceeded = false
        var timerId: Int? = null
        fun proceed() {
            if (proceeded) return
            proceeded = true
            timerId?.let { window.clearTimeout(it) }
            timerId = null
            active.session.close(remainingMillis(round) <= 0.0).forwardTo(done)
        }
        timerId = setTimeoutMs(ceil(remaining).toInt().coerceAtLeast(1)) { timerId = null; proceed() }
        onAllSettled(active.inFlight.toList()) { proceed() }
        return done
    }

    private fun detach(immediate: Boolean, round: BrowserPageHideFlushRound?) {
        val active = slot ?: return
        slot = null
        val closeTask = closeSlot(active, immediate, round)
        closingTasks.add(closeTask)
        closeTask.invokeOnCompletion { closingTasks.remove(closeTask) }
    }

    private fun startCloseAll(): CompletableDeferred<Unit> {
        closed = true
        val done = CompletableDeferred<Unit>()
        closeDeferred = done
        detachPageListenersIfNeeded()
        val round = if (config.flushOnPageHide) currentBrowserPageHideFlushRound() else null
        val draining = round != null && expiredRoundEpoch != round.epoch &&
            (drain?.round?.epoch == round.epoch || slot?.inFlight?.isNotEmpty() == true)
        cancelDrain()
        expiredRoundEpoch = null
        detach(immediate = false, round = if (draining) round else null)
        onAllSettled(closingTasks.toList()) { firstFailure ->
            if (firstFailure != null) done.completeExceptionally(firstFailure) else done.complete(Unit)
        }
        return done
    }
}

private data class RawBatchOutcome(val results: JsAny?, val persistent: Boolean)
private class ExecSubmission(val deferred: CompletableDeferred<RawBatchOutcome>, val cancelBeforeDispatch: () -> Boolean)

private interface SqliteSession {
    fun exec(statements: JsArray<JsStatement>, transactional: Boolean): ExecSubmission
    fun close(immediate: Boolean): CompletableDeferred<Unit>
}

private fun openSession(config: SqliteOpenConfig, onDead: () -> Unit): SqliteSession {
    val persistent = config.location as? SqliteLocation.Persistent
    val locks = JsGlobalThis.navigator?.locks
    val channel = if (persistent != null && locks != null && JsGlobalThis.BroadcastChannel is JsFunction) {
        runCatching { BroadcastChannel(browserBroadcastChannelName(persistent.browserPoolDirectory)) }.getOrNull()
    } else null
    return if (channel == null || persistent == null || locks == null) SqliteWorkerHandle(config) { onDead() }
    else CoordinatedSession(config, persistent.browserPoolDirectory, channel, locks, onDead)
}

private class SqliteWorkerHandle(
    config: SqliteOpenConfig,
    private val onFatal: (SqliteBatchFailure) -> Unit,
) : SqliteSession {
    private val worker: Worker = Worker(resolveBrowserSqliteWorkerUrl(), moduleWorkerOptions())
    private val pendingRegistry = SqliteWorkerPendingRegistry<JsAny?>()
    private var closing: Boolean = false
    private var fatalNotified: Boolean = false
    private var initRequestId: Int? = null
    val ready: CompletableDeferred<Boolean> = CompletableDeferred()

    init {
        worker.onerror = { event ->
            event.preventDefault()
            failFatal(ioFailure((event as? ErrorEvent)?.message?.takeIf(String::isNotEmpty) ?: "SQLite worker crashed."))
        }
        addBrowserEventListener(worker, "messageerror") { failFatal(ioFailure("SQLite worker message deserialization failed.")) }
        worker.onmessage = { event ->
            val data = event.data
            if (data != null && isJsPlainObject(data)) {
                val reply = data.unsafeCast<JsMessage>()
                val replyId = reply.id.asIntOrNull()
                if (replyId != null) {
                    val ok = reply.ok.asBooleanOrNull()
                    val error = if (ok == false) parseWireError(reply.error, "SQLite worker operation failed.") else null
                    pendingRegistry.settleReply(replyId, ok, reply.result, error)
                }
                if (reply.fatal.asBooleanOrNull() == true) {
                    val reason = if (replyId != null && replyId == initRequestId) {
                        parseWireError(reply.error, "SQLite worker initialization failed.")
                    } else ioFailure("SQLite worker closed after a fatal error.")
                    failFatal(reason)
                }
            }
        }
        val initCall = send(
            buildMessage = { id -> workerMsg(id, "initialize") { this.config = buildWorkerConfig(config) } },
            onAssignedId = { initRequestId = it },
        )
        initCall.onDone(
            onFail = { cause ->
                val failure = normalizeThrowableToFailure(cause, "SQLite worker initialization failed.")
                ready.completeExceptionally(SqliteWorkerFailureCarrier(failure))
                failFatal(failure)
            },
            onOk = { rawPersistent ->
                if (rawPersistent is JsBoolean) ready.complete(rawPersistent.toBoolean())
                else {
                    val invalid = SqliteBatchFailure(SqliteWorkerErrorKind.InvalidResult, null, "Invalid SQLite worker durability.")
                    ready.completeExceptionally(SqliteWorkerFailureCarrier(invalid))
                    failFatal(invalid)
                }
            },
        )
    }

    private fun workerMsg(id: Int, type: String, fill: JsMessage.() -> Unit = {}): JsMessage =
        jsObj { this.id = id.toJsNumber(); this.type = type.toJsString(); fill() }

    private fun stop(reason: SqliteBatchFailure?) {
        pendingRegistry.stop(reason, beforeSettle = { runCatching { worker.terminate() } })
    }

    private fun failFatal(reason: SqliteBatchFailure) {
        stop(reason)
        if (!closing && !fatalNotified) { fatalNotified = true; onFatal(reason) }
    }

    private fun send(
        buildMessage: (Int) -> JsAny,
        timeoutMillis: Int = BROWSER_WORKER_TIMEOUT_MILLIS,
        onAssignedId: ((Int) -> Unit)? = null,
    ): CompletableDeferred<JsAny?> {
        val deferred = CompletableDeferred<JsAny?>()
        var timerId: Int? = null
        val id = pendingRegistry.register(
            onClearTimer = {
                timerId?.let { window.clearTimeout(it) }
                timerId = null
            },
            onSuccess = { deferred.complete(it) },
            onFailure = { deferred.completeExceptionally(SqliteWorkerFailureCarrier(it)) },
        ) ?: run {
            deferred.completeExceptionally(SqliteWorkerFailureCarrier(ioFailure("SQLite worker is stopped.")))
            return deferred
        }
        onAssignedId?.invoke(id)
        timerId = setTimeoutMs(timeoutMillis) {
            timerId = null
            pendingRegistry.settleFailure(id, ioFailure("SQLite worker request timed out."))
        }
        try {
            worker.postMessage(buildMessage(id))
        } catch (err: Throwable) {
            pendingRegistry.settleFailure(id, normalizeThrowableToFailure(err, "Failed to post message to SQLite worker."))
        }
        return deferred
    }

    fun execRaw(statements: JsArray<JsStatement>, transactional: Boolean): CompletableDeferred<RawBatchOutcome> {
        val out = CompletableDeferred<RawBatchOutcome>()
        ready.onDone(
            onFail = { cause ->
                val initFailure = normalizeThrowableToFailure(cause, "SQLite initialization failed.")
                out.completeExceptionally(SqliteWorkerFailureCarrier(beforeDispatchFailure(initFailure.kind.wireName, initFailure.message)))
            },
            onOk = { persistent ->
                send(buildMessage = { id ->
                    workerMsg(id, "exec") {
                        this.statements = statements; this.transactional = transactional.toJsBoolean()
                    }
                }).onDone(
                    onFail = { out.completeExceptionally(SqliteWorkerFailureCarrier(normalizeThrowableToFailure(it, "SQLite worker operation failed."))) },
                    onOk = { out.complete(RawBatchOutcome(it, persistent)) },
                )
            },
        )
        return out
    }

    override fun exec(statements: JsArray<JsStatement>, transactional: Boolean): ExecSubmission =
        ExecSubmission(execRaw(statements, transactional)) { false }

    override fun close(immediate: Boolean): CompletableDeferred<Unit> = close(immediate, null)

    fun close(immediate: Boolean, reason: SqliteBatchFailure?): CompletableDeferred<Unit> {
        closing = true
        if (!immediate && !pendingRegistry.stopped) {
            val done = CompletableDeferred<Unit>()
            send(
                buildMessage = { id -> workerMsg(id, "close") },
                timeoutMillis = BROWSER_GRACEFUL_CLOSE_TIMEOUT_MILLIS,
            ).invokeOnCompletion { stop(reason); done.complete(Unit) }
            return done
        }
        stop(reason)
        return CompletableDeferred(Unit)
    }
}

private class CoordinatedSession(
    private val config: SqliteOpenConfig,
    poolDirectory: String,
    private val channel: BroadcastChannel,
    locks: JsLockManager,
    private val onDead: () -> Unit,
) : SqliteSession {
    private class PendingRpc(val id: String, val statements: JsArray<JsStatement>, val transactional: Boolean) {
        val dispatchState = SqliteBatchDispatchState()
        val deferred = CompletableDeferred<RawBatchOutcome>()
        var timerId: Int? = null
        fun clearTimer() { timerId?.let { window.clearTimeout(it) }; timerId = null }
    }

    private val tabId: String = generateTabId()
    private val abortController: JsAny = createBrowserAbortController()
    private val pending = LinkedHashMap<String, PendingRpc>()
    private val serveGate = SqliteServeDrainGate()
    private val lockDone = CompletableDeferred<Unit>()
    private var seq: Int = 0
    private var closed: Boolean = false
    private var terminating: Boolean = false
    private var channelClosed: Boolean = false
    private var becomingLeader: Boolean = false
    private var teardownDeferred: CompletableDeferred<Unit>? = null
    private var epoch: String? = null
    private var worker: SqliteWorkerHandle? = null
    private var releaseLock: (() -> Unit)? = null
    private var knownEpoch: String? = null
    private var fatalFailure: SqliteBatchFailure? = null

    init {
        channel.onmessage = { handleChannelMessage(it.data) }
        locks.request(browserLeaderLockName(poolDirectory), buildLockOptions(browserAbortSignal(abortController))) {
            acquireLeaderLock()
        }.then<JsAny?>(
            onFulfilled = { lockDone.complete(Unit); null },
            onRejected = { lockError ->
                if (!closed && !terminating) failSession(parseWireError(lockError, "SQLite leader lock request failed."))
                lockDone.complete(Unit)
                null
            },
        )
        postMsg("leader-ping") { senderId = tabId.toJsString() }
    }

    private fun postMsg(type: String, fill: JsMessage.() -> Unit) {
        runCatching { channel.postMessage(jsObj<JsMessage> { this.type = type.toJsString(); fill() }) }
    }

    private fun finishSuccess(req: PendingRpc, results: JsAny?, persistent: Boolean) {
        if (pending[req.id] !== req || !req.dispatchState.settleSuccess()) return
        req.clearTimer(); pending.remove(req.id)
        req.deferred.complete(RawBatchOutcome(results, persistent))
    }

    private fun finishFailure(req: PendingRpc, failure: SqliteBatchFailure) {
        if (pending[req.id] !== req) return
        req.clearTimer(); pending.remove(req.id)
        req.deferred.completeExceptionally(SqliteWorkerFailureCarrier(failure))
    }

    private fun transmitToLeader(req: PendingRpc, targetEpoch: String) {
        if (epoch != null && targetEpoch == epoch) {
            serve(req.id, tabId, req.statements, req.transactional)
            return
        }
        try {
            channel.postMessage(
                jsObj<JsMessage> {
                    type = "rpc-req".toJsString(); id = req.id.toJsString(); senderId = tabId.toJsString()
                    statements = req.statements; transactional = req.transactional.toJsBoolean()
                    this.targetEpoch = targetEpoch.toJsString()
                },
            )
        } catch (err: Throwable) {
            val failure = normalizeThrowableToFailure(err, "Failed to post SQLite RPC request.")
            req.dispatchState.settleFailure(failure.kind.wireName, failure.sqliteCode, failure.message)
                ?.let { finishFailure(req, it) }
        }
    }

    private fun onLeaderReady(leader: String) {
        knownEpoch = leader
        for (req in pending.values.toList()) {
            when (val d = req.dispatchState.onLeaderReady(leader)) {
                SqliteLeaderReadyDecision.Ignore, SqliteLeaderReadyDecision.KeepWaiting -> Unit
                is SqliteLeaderReadyDecision.Dispatch -> transmitToLeader(req, d.targetEpoch)
                is SqliteLeaderReadyDecision.Fail -> finishFailure(req, d.failure)
            }
        }
    }

    private fun onLeaderClosing(closingEpoch: String) {
        if (knownEpoch == closingEpoch) knownEpoch = null
        for (req in pending.values.toList()) {
            when (val d = req.dispatchState.onLeaderClosing(closingEpoch)) {
                SqliteLeaderClosingDecision.Ignore, SqliteLeaderClosingDecision.KeepWaiting -> Unit
                is SqliteLeaderClosingDecision.Fail -> finishFailure(req, d.failure)
            }
        }
    }

    private fun failSession(failure: SqliteBatchFailure): CompletableDeferred<Unit> {
        if (closed) return CompletableDeferred(Unit)
        teardownDeferred?.let { return it }
        terminating = true
        fatalFailure = failure
        abortBrowserController(abortController)
        val closingEpoch = epoch; epoch = null
        val activeWorker = worker; worker = null
        val teardown = CompletableDeferred<Unit>()
        teardownDeferred = teardown
        onDead()
        fun finalizeTeardown() {
            for (req in pending.values.toList()) {
                req.dispatchState.settleFatal(failure.kind.wireName, failure.sqliteCode, failure.message)?.let { finishFailure(req, it) }
            }
            pending.clear()
            if (closingEpoch != null) postMsg("leader-closing") { epoch = closingEpoch.toJsString() }
            closed = true; channelClosed = true
            runCatching { channel.close() }
            releaseLock?.invoke()
            teardown.complete(Unit)
        }
        // Ensure any remaining worker pending calls settle before waiting for follower serves to post replies.
        activeWorker?.close(immediate = true, reason = failure)
        serveGate.awaitDrained { finalizeTeardown() }
        return teardown
    }

    private fun acquireLeaderLock(): Promise<JsAny?> {
        if (closed || terminating) return Promise.resolve<JsAny?>(null)
        becomingLeader = true
        knownEpoch?.let(::onLeaderClosing)
        return Promise<JsAny?> { resolveLock, _ ->
            var lockReleased = false
            fun finishLockRelease() {
                epoch?.let { epoch = null; postMsg("leader-closing") { epoch = it.toJsString() } }
                val activeWorker = worker; worker = null
                if (activeWorker != null) activeWorker.close(immediate = closed || terminating).invokeOnCompletion { resolveLock(null) }
                else resolveLock(null)
            }
            fun triggerLockRelease() {
                if (lockReleased) return
                lockReleased = true
                val td = teardownDeferred
                if (td != null) td.invokeOnCompletion { finishLockRelease() } else finishLockRelease()
            }
            releaseLock = ::triggerLockRelease

            val createdWorker = try {
                SqliteWorkerHandle(config) { failSession(it) }
            } catch (initErr: Throwable) {
                if (!closed) failSession(normalizeThrowableToFailure(initErr, "SQLite leader initialization failed."))
                triggerLockRelease()
                return@Promise
            }
            if (closed || terminating) {
                createdWorker.close(immediate = true)
                triggerLockRelease()
                return@Promise
            }
            worker = createdWorker
            createdWorker.ready.invokeOnCompletion { initCause ->
                when {
                    initCause != null -> {
                        if (!closed) failSession(normalizeThrowableToFailure(initCause, "SQLite leader initialization failed."))
                        triggerLockRelease()
                    }
                    closed || terminating -> triggerLockRelease()
                    else -> {
                        epoch = tabId
                        onLeaderReady(tabId)
                        postMsg("leader-ready") { epoch = tabId.toJsString() }
                    }
                }
            }
        }
    }

    private fun serve(id: String, senderId: String, statements: JsArray<JsStatement>, transactional: Boolean) {
        fun postErr(f: SqliteBatchFailure) = postMsg("rpc-res") {
            this.id = id.toJsString(); targetId = senderId.toJsString(); ok = false.toJsBoolean(); error = buildWireError(f)
        }
        fun respondFail(f: SqliteBatchFailure) {
            if (channelClosed) return
            if (senderId == tabId) {
                pending[id]?.let { req ->
                    req.dispatchState.settleFailure(f.kind.wireName, f.sqliteCode, f.message)?.let { finishFailure(req, it) }
                }
            } else postErr(f)
        }
        val activeWorker = worker
        if (activeWorker == null || closed || terminating) { respondFail(ioFailure("SQLite leader worker is unavailable.")); return }
        val finishServe = serveGate.enter()
        activeWorker.execRaw(statements, transactional).onDone(
            onFail = { cause ->
                try {
                    respondFail(normalizeThrowableToFailure(cause, "SQLite execution failed."))
                } finally {
                    finishServe()
                }
            },
            onOk = { outcome ->
                try {
                    if (!channelClosed) {
                        if (senderId == tabId) pending[id]?.let { finishSuccess(it, outcome.results, outcome.persistent) }
                        else if (outcome.results != null) postMsg("rpc-res") {
                            this.id = id.toJsString(); targetId = senderId.toJsString()
                            ok = true.toJsBoolean(); results = outcome.results; persistent = outcome.persistent.toJsBoolean()
                        } else postErr(SqliteBatchFailure(SqliteWorkerErrorKind.InvalidResult, null, "Invalid SQLite worker response."))
                    }
                } finally {
                    finishServe()
                }
            },
        )
    }

    private fun handleChannelMessage(rawData: JsAny?) {
        if (closed || terminating || rawData == null || !isJsPlainObject(rawData)) return
        val data = rawData.unsafeCast<JsMessage>()
        when (data.type.asStringOrNull()) {
            "leader-ping" -> epoch?.let { postMsg("leader-ready") { epoch = it.toJsString() } }
            "leader-ready" -> data.epoch.asStringOrNull()?.let { if (epoch == null && !becomingLeader) onLeaderReady(it) }
            "leader-closing" -> data.epoch.asStringOrNull()?.let(::onLeaderClosing)
            "rpc-req" -> {
                val currentEpoch = epoch ?: return
                val targetEpoch = data.targetEpoch
                if (targetEpoch != null && targetEpoch.asStringOrNull() != currentEpoch) return
                val id = data.id.asStringOrNull() ?: return
                val senderId = data.senderId.asStringOrNull() ?: return
                val rawStmts = data.statements?.takeIf { JsArrayStatics.isArray(it) } ?: return
                serve(id, senderId, rawStmts.unsafeCast<JsArray<JsStatement>>(), data.transactional.asBooleanOrNull() == true)
            }
            "rpc-res" -> {
                if (data.targetId.asStringOrNull() != tabId) return
                val req = data.id.asStringOrNull()?.let { pending[it] } ?: return
                if (!req.dispatchState.canAcceptRpcResponse()) return
                val ok = data.ok.asBooleanOrNull()
                val persistent = data.persistent.asBooleanOrNull()
                when {
                    ok == true && persistent != null -> finishSuccess(req, data.results, persistent)
                    ok != false -> req.dispatchState.settleInvalidResult("Invalid SQLite RPC response.")?.let { finishFailure(req, it) }
                    else -> {
                        val f = parseWireError(data.error, "SQLite operation failed.")
                        req.dispatchState.settleFailure(f.kind.wireName, f.sqliteCode, f.message)?.let { finishFailure(req, it) }
                    }
                }
            }
        }
    }

    override fun exec(statements: JsArray<JsStatement>, transactional: Boolean): ExecSubmission {
        if (closed) return failedSubmission(beforeDispatchFailure(null, "SQLite database is closed."))
        fatalFailure?.let { return failedSubmission(beforeDispatchFailure(it.kind.wireName, it.message, "SQLite session failed.")) }
        if (terminating) return failedSubmission(beforeDispatchFailure(null, "SQLite session failed."))
        val activeWorker = worker
        if (epoch != null && activeWorker != null) return ExecSubmission(activeWorker.execRaw(statements, transactional)) { false }
        val id = "$tabId:${++seq}"
        val req = PendingRpc(id, statements, transactional)
        req.timerId = setTimeoutMs(BROWSER_RPC_TIMEOUT_MILLIS) {
            req.timerId = null
            req.dispatchState.settleTimeout()?.let { finishFailure(req, it) }
        }
        pending[id] = req
        val target = knownEpoch
        if (target != null) { if (req.dispatchState.markDispatched(target)) transmitToLeader(req, target) }
        else postMsg("leader-ping") { senderId = tabId.toJsString() }
        return ExecSubmission(req.deferred) {
            if (req.dispatchState.cancelBeforeDispatch()) { pending.remove(id); req.clearTimer(); req.deferred.cancel(); true }
            else false
        }
    }

    override fun close(immediate: Boolean): CompletableDeferred<Unit> {
        val done = CompletableDeferred<Unit>()
        val td = teardownDeferred
        if (terminating && td != null) { td.invokeOnCompletion { lockDone.forwardTo(done) }; return done }
        if (closed) { lockDone.forwardTo(done); return done }
        closed = true; channelClosed = true
        abortBrowserController(abortController)
        epoch?.let { epoch = null; postMsg("leader-closing") { epoch = it.toJsString() } }
        runCatching { channel.close() }
        for (req in pending.values.toList()) req.dispatchState.settleClosed()?.let { finishFailure(req, it) }
        pending.clear()
        val activeWorker = worker; worker = null
        fun releaseAndWait() {
            releaseLock?.invoke()
            lockDone.forwardTo(done)
        }
        if (!immediate && activeWorker != null) {
            activeWorker.close(immediate = false).invokeOnCompletion { releaseAndWait() }
        } else {
            activeWorker?.close(immediate = true)
            releaseAndWait()
        }
        return done
    }
}

private fun failedSubmission(failure: SqliteBatchFailure): ExecSubmission =
    ExecSubmission(CompletableDeferred<RawBatchOutcome>().apply { completeExceptionally(SqliteWorkerFailureCarrier(failure)) }) { false }

private fun generateTabId(): String {
    val crypto = JsGlobalThis.crypto
    if (crypto != null && JsReflect.get(crypto, "randomUUID".toJsString()) is JsFunction) {
        runCatching { crypto.randomUUID() }.getOrNull()?.takeIf(String::isNotEmpty)?.let { return it }
    }
    return "${browserMonotonicNowMs().toLong()}-${Random.nextLong().toULong().toString(16)}"
}

private fun <T> CompletableDeferred<T>.onDone(onFail: (Throwable) -> Unit, onOk: (T) -> Unit) {
    invokeOnCompletion { cause -> if (cause != null) onFail(cause) else onOk(getCompleted()) }
}

private fun CompletableDeferred<Unit>.forwardTo(target: CompletableDeferred<Unit>) {
    invokeOnCompletion { cause -> if (cause != null) target.completeExceptionally(cause) else target.complete(Unit) }
}

private fun onAllSettled(tasks: List<CompletableDeferred<*>>, onDone: (Throwable?) -> Unit) {
    if (tasks.isEmpty()) { onDone(null); return }
    var remaining = tasks.size
    var firstFailure: Throwable? = null
    for (task in tasks) {
        task.invokeOnCompletion { cause ->
            if (cause != null && firstFailure == null) firstFailure = cause
            if (--remaining == 0) onDone(firstFailure)
        }
    }
}
