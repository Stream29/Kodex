package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentruntime.impl.TurnStreamPublisher
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.streamingCursor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import io.github.oshai.kotlinlogging.KotlinLogging

private val streamingLogger = KotlinLogging.logger {}

/** Adapts TurnRunner's structured provider output to the one retained Redis stream. */
internal class CloudTurnStreaming(
    private val turns: TurnStore,
    private val streams: RedisStreamingStore,
    private val database: PostgresDatabase,
    private val scope: CoroutineScope,
) : TurnStore by turns, TurnStreamPublisher, AutoCloseable {
    private val active = ConcurrentHashMap<Pair<AgentId, TurnStream>, Output>()
    private val hooks = MutableSharedFlow<CloudNotificationHookEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val hookEvents = hooks.asSharedFlow()
    private val finalMessages = ConcurrentHashMap<Pair<AgentId, TurnLeaseId>, CloudNotificationHookEvent.TurnCompleted>()

    override suspend fun publishHead(agentId: AgentId, head: TimelineHead) {
        turns.publishHead(agentId, head)
        if (head.headIndex < 0) return
        observeHook {
            val turn = turns.getTurnState(agentId) as? TurnState.Active ?: return@observeHook
            val storage = PostgresAgentStorage.open(database, agentId)
            val commits = storage.getCommitExact(head.headIndex, expectedRevertClock = head.revertClock)
            val key = agentId to turn.leaseId
            val final = commits.lastOrNull { it.commit.commitType == AgentCommitType.AssistantMessageFinal }
            if (commits.any { it.commit.commitType == AgentCommitType.Error } ||
                commits.any { it.commit is AskUserSnapshot } &&
                storage.getLastCommitsIn(0..head.headIndex, AgentCommitType.TurnTerminalTypes, 1, head.revertClock)
                    .lastOrNull()?.commit?.commitType == AgentCommitType.Error
            ) {
                finalMessages.remove(key)
            } else if (final != null) {
                finalMessages[key] = CloudNotificationHookEvent.TurnCompleted(agentId, head.revertClock, head.headIndex, final.ordinal)
            } else if (commits.any { it.commit.commitType == AgentCommitType.UserMessage }) {
                finalMessages.remove(key)
            }
            val snapshot = commits.lastOrNull { it.commit is AskUserSnapshot }?.commit as? AskUserSnapshot
            if (snapshot != null) {
                val previous = if (head.headIndex == 0) emptyList() else storage.getAskUsersAt(head.headIndex - 1)
                for (ask in snapshot.entries) {
                    if (ask.isPending && previous.none { it.askId == ask.askId }) {
                        hooks.tryEmit(CloudNotificationHookEvent.AskUserCreated(agentId, head.revertClock, ask.askId))
                    }
                }
            }
        }
    }

    override suspend fun releaseAndWake(agentId: AgentId, leaseId: TurnLeaseId) {
        // Sample the exact owner before release; never infer a stop from a later lease.
        val turn = turns.getTurnState(agentId) as? TurnState.Active
        turns.releaseAndWake(agentId, leaseId)
        val final = finalMessages.remove(agentId to leaseId)
        if (turn?.leaseId == leaseId && turn.phase != TurnPhase.Cancelling && final != null) hooks.tryEmit(final)
    }

    override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
        turns.publishTurnError(agentId, error)
        if (error.kind !in setOf("turn", "stop", "fail_turn")) return
        observeHook {
            val lease = turns.getTurnState(agentId) as? TurnState.Active
            if (lease != null) finalMessages.remove(agentId to lease.leaseId)
            val head = PostgresAgentStorage.open(database, agentId).currentHead()
            hooks.tryEmit(CloudNotificationHookEvent.TurnFailed(agentId, head.revertClock, error))
        }
    }

    private suspend inline fun observeHook(block: () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            streamingLogger.warn(failure) { "Could not project a live notification hook event." }
        }
    }

    override suspend fun transitionTurnState(agentId: AgentId, expected: TurnState.Active, next: TurnState.Active): Boolean {
        val previous = (expected.phase as? TurnPhase.RequestLlm)?.stream
        val stream = (next.phase as? TurnPhase.RequestLlm)?.stream
        if (stream == previous) return turns.transitionTurnState(agentId, expected, next)
        if (stream != null) check(streams.initialize(agentId, stream)) { "Streaming flow ID was already used." }
        if (!turns.transitionTurnState(agentId, expected, next)) return false
        if (previous != null) active.remove(agentId to previous)?.renewal?.cancel()
        if (stream != null) {
            val key = agentId to stream
            val output = Output()
            active[key] = output
            output.renewal = scope.launch {
                try {
                    do {
                        delay(streams.renewalInterval)
                    } while (streams.renew(agentId, stream))
                } finally {
                    active.remove(key, output)
                }
            }
        }
        return true
    }

    override suspend fun publish(agentId: AgentId, stream: TurnStream, offset: Long, event: AgentStreamEvent) {
        val output = active[agentId to stream] ?: return
        for (delta in output.project(event)) {
            if (!streams.append(agentId, stream.streamingCursor(output.offset), delta)) return
            output.offset++
        }
    }

    override fun close() {
        for (output in active.values) output.renewal?.cancel()
        active.clear()
        finalMessages.clear()
    }

    // TurnRunner serializes callbacks. Source events may yield zero or several append-only frames.
    private class Output {
        var renewal: Job? = null
        var offset = 0uL
        private var nextPart = 0u
        private var part: UInt? = null
        private var phase: MessagePhase? = null
        private var tool: Pair<String, String>? = null
        private val slotLengths = mutableMapOf<String, Int>()

        fun project(event: AgentStreamEvent): List<StreamingDelta> = buildList {
            fun end() {
                part?.let { add(StreamingDelta.PartEnded(it)) }
                part = null
                phase = null
                tool = null
                slotLengths.clear()
            }
            fun start(): UInt {
                end()
                return nextPart++.also { part = it; add(StreamingDelta.PartStarted(it)) }
            }
            fun append(slot: String, text: String, replacement: Boolean, frame: (UInt, String) -> StreamingDelta) {
                val index = part ?: return
                val length = slotLengths[slot] ?: 0
                val suffix = if (replacement) text.drop(length) else text
                slotLengths[slot] = length + suffix.length
                if (suffix.isNotEmpty()) add(frame(index, suffix))
            }
            when (event) {
                is AgentStreamEvent.MessageStarted -> {
                    start()
                    phase = event.phase ?: MessagePhase.FinalAnswer
                }
                is AgentStreamEvent.AgentMessageStarted -> {
                    start()
                    phase = MessagePhase.Commentary
                }
                is AgentStreamEvent.ReasoningStarted -> {
                    val index = start()
                    event.initialSummary?.takeIf(String::isNotEmpty)?.let { add(StreamingDelta.ReasoningDelta(index, it)) }
                }
                is AgentStreamEvent.ToolCallStarted -> {
                    val index = start()
                    val id = event.callId ?: "part-$index"
                    tool = id to event.name
                    add(StreamingDelta.ToolCallDelta(index, id, event.name, event.initialInput.orEmpty()))
                }
                is AgentStreamEvent.TextDelta -> phase?.let { phase ->
                    append(event.slot, event.delta, false) { index, text -> StreamingDelta.MessageDelta(index, phase, text) }
                }
                is AgentStreamEvent.TextReplace -> phase?.let { phase ->
                    append(event.slot, event.text, true) { index, text -> StreamingDelta.MessageDelta(index, phase, text) }
                }
                is AgentStreamEvent.ReasoningDelta -> append(event.slot, event.delta, false) { index, text ->
                    StreamingDelta.ReasoningDelta(index, text)
                }
                is AgentStreamEvent.ReasoningReplace -> append(event.slot, event.text, true) { index, text ->
                    StreamingDelta.ReasoningDelta(index, text)
                }
                is AgentStreamEvent.ToolInputDelta -> tool?.let { (id, name) ->
                    part?.let { add(StreamingDelta.ToolCallDelta(it, id, name, event.delta)) }
                }
                AgentStreamEvent.PartEnded -> end()
                is AgentStreamEvent.ToolStatusChanged, is AgentStreamEvent.UnknownItem -> Unit
            }
        }
    }
}
