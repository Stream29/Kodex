package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpSessionService
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpStopEvent
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentruntime.contract.AcpAwaitRegistrar
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpSessionStoppedEvent
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.Notification.AcpSessionStopped.Outcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlin.time.Clock

private val acpLogger = KotlinLogging.logger {}

internal class CloudAcpAwaitRegistrar(private val sessions: () -> AcpSessionService?) : AcpAwaitRegistrar {
    override suspend fun state(sessionId: Int): AcpAwaitRegistrar.State {
        val summary = sessions()?.getSessionSummary(AcpSessionId(sessionId))
            ?: return AcpAwaitRegistrar.State.Missing
        return when (val state = summary.state) {
            is AcpSessionStateValue.Running -> AcpAwaitRegistrar.State.Running(state.turnId)
            else -> AcpAwaitRegistrar.State.Stopped
        }
    }

    override suspend fun registerOrCheckReady(sessionId: Int, turnId: String, agentId: AgentId): Boolean =
        sessions()?.registerAwaitOrCheckReady(AcpSessionId(sessionId), turnId, agentId.value) ?: true
}

internal class CloudAcpStopEvents(private val eventBus: () -> AgentEventBus, private val clock: Clock) {
    private val mutableNotifications = MutableSharedFlow<Notification>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val notifications = mutableNotifications.asSharedFlow()

    private val stopSignals = MutableSharedFlow<AcpSessionId?>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    fun observeStopSignals(id: AcpSessionId) = stopSignals
        .onSubscription { emit(null) }
        .filter { it == null || it == id }
        .map { Unit }

    fun publishAskCreated(sessionId: AcpSessionId, entry: AcpAskUserEntry, turnId: String?) {
        mutableNotifications.tryEmit(Notification.AcpAskUserCreated(sessionId, entry, turnId))
    }

    suspend fun publish(event: AcpStopEvent, waiters: Set<Int>) {
        stopSignals.tryEmit(event.sessionId)
        val (reason, summary, outcome) = when (event) {
            is AcpStopEvent.TurnCompleted -> Triple(
                event.stopReason, event.lastAssistantText, Outcome.TurnCompleted(event.stopReason, event.lastAssistantText),
            )
            is AcpStopEvent.AwaitingAnswer -> {
                val questions = event.questions.map { it.question }
                // The ask hook already fired on creation, but this stop still wakes turn waiters.
                Triple("awaiting_answer", questions.joinToString("\n"), null)
            }
            is AcpStopEvent.TurnFailed -> Triple("failed", event.message, Outcome.TurnFailed(event.message))
            is AcpStopEvent.TurnCancelled -> Triple("cancelled", null, null)
        }
        if (outcome != null) {
            mutableNotifications.tryEmit(Notification.AcpSessionStopped(event.sessionId.value, event.turnId, outcome))
        }
        if (waiters.isEmpty()) return
        val stable = StableAcpSessionStoppedEvent(
            event.sessionId.value, event.turnId, reason, summary?.take(4_096), clock.now(),
        )
        for (waiter in waiters) {
            try {
                eventBus().submitAcpSessionStopped(AgentId(waiter), stable)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // A deleted waiter or failed wakeup must not change the completed ACP turn's outcome
                // or prevent delivery to the other waiters.
                acpLogger.warn(failure) { "Could not wake agent $waiter for ACP session ${event.sessionId.value}." }
            }
        }
    }
}
