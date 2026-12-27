package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.shellclient.InteractiveStdout.Seal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

internal class TerminalDispatch(val environmentId: EnvironmentId, val dispatchTicket: String)

internal enum class TerminalMetadataOutcome { Accepted, Retry, Gone, Rejected }

/** One cancellable HTTP attempt. Map auth and format errors to Rejected, never to Retry. */
internal fun interface TerminalMetadataTransport {
    suspend fun report(
        dispatch: TerminalDispatch,
        terminalId: EnvironmentTerminalRef,
        totalByteCount: ULong,
        exitCode: Int?,
    ): TerminalMetadataOutcome
}

/** Single owner job, independent of the control connection and of output retention. */
internal class TerminalMetadataReporter(
    private val terminalId: EnvironmentTerminalRef,
    private val dispatch: TerminalDispatch,
    private val transport: TerminalMetadataTransport,
    private val heartbeatMillis: Long,
    totalByteCount: StateFlow<ULong>,
    seal: StateFlow<Seal?>,
    exitCode: Deferred<Int>,
    isKilled: () -> Boolean,
    onGone: suspend () -> Unit,
) {
    private class Live(
        val count: StateFlow<ULong>,
        val seal: StateFlow<Seal?>,
        val exitCode: Deferred<Int>,
        val isKilled: () -> Boolean,
        val onGone: suspend () -> Unit,
    )

    private var live: Live? = Live(totalByteCount, seal, exitCode, isKilled, onGone)

    suspend fun run() {
        // The lazy job captures only this reporter. Drop the session and callbacks before retrying.
        val sealed = try {
            awaitFinal(checkNotNull(live))
        } finally {
            live = null
        } ?: return
        val (snapshot, code) = sealed
        // The platform already confirmed exit. A final 410 stops delivery; never target a new ref.
        withTimeoutOrNull(120.seconds - snapshot.sealedAt.elapsedNow()) {
            deliver(snapshot.totalByteCount, code)
        }
    }

    private suspend fun awaitFinal(session: Live): Pair<Seal, Int>? {
        if (session.seal.value == null && !session.exitCode.isCompleted) {
            val outcome = coroutineScope {
                val heartbeat = async { heartbeatUntilStopped(session) }
                val sealed = async { session.seal.first { it != null } }
                try {
                    select<TerminalMetadataOutcome?> {
                        heartbeat.onAwait { it }
                        sealed.onAwait { null }
                        session.exitCode.onJoin { null }
                    }
                } finally {
                    sealed.cancel()
                    heartbeat.cancelAndJoin()
                }
            }
            if (outcome == TerminalMetadataOutcome.Gone) session.onGone()
            if (outcome != null) return null
        }
        // A successful platform exit must publish the seal first. Never infer an exit on abort.
        val snapshot = session.seal.value ?: return null
        if (snapshot.incomplete || session.isKilled()) return null
        val code = try {
            withTimeoutOrNull(120.seconds - snapshot.sealedAt.elapsedNow()) { session.exitCode.await() }
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            null
        } ?: return null
        return if (session.isKilled()) null else snapshot to code
    }

    private suspend fun heartbeatUntilStopped(session: Live): TerminalMetadataOutcome? {
        while (true) {
            delay(heartbeatMillis)
            if (session.seal.value != null || session.exitCode.isCompleted || session.isKilled()) return null
            val outcome = deliver(session.count.value, null)
            if (outcome != TerminalMetadataOutcome.Accepted) return outcome
        }
    }

    private suspend fun deliver(count: ULong, code: Int?): TerminalMetadataOutcome {
        var backoff = 200L
        while (true) {
            currentCoroutineContext().ensureActive()
            val outcome = try {
                withTimeoutOrNull(15.seconds) { transport.report(dispatch, terminalId, count, code) }
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                TerminalMetadataOutcome.Retry
            }
            if (outcome != null && outcome != TerminalMetadataOutcome.Retry) return outcome
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(5_000L)
        }
    }
}
