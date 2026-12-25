package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamPublishResult
import io.github.stream29.kodex.agentruntime.contract.TurnStreamSink
import io.github.stream29.kodex.agentruntime.contract.TurnStreamWriter
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.executionPositionInGroup
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.contract.TurnStreamRenewalResult
import io.github.stream29.kodex.agentturn.contract.TurnStreamSealResult
import io.github.stream29.kodex.agentturn.redis.RedisTurnStreamAppendResult
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.streamingCursor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentHashMap

private val streamingLogger = KotlinLogging.logger {}
private val TerminalErrorKinds: Set<String> = setOf("turn", "stop")
private const val MaxCompletionDedupEntries: Int = 4096
private const val MaxUnsentDeltas: Int = 64
private const val MaxUnsentCodeUnits: Long = 8_388_608L
private val PendingToolStreamKinds: Set<String> = setOf("function", "custom", "client_tool_search")

private fun canBufferUnsent(existing: List<StreamingDelta>, incoming: List<StreamingDelta>): Boolean {
    if (incoming.size > MaxUnsentDeltas - existing.size) return false
    var codeUnits = 0L
    fun add(delta: StreamingDelta): Boolean {
        val remaining = MaxUnsentCodeUnits - codeUnits
        val deltaUnits = when (delta) {
            is StreamingDelta.PartStarted, is StreamingDelta.PartEnded -> 0L
            is StreamingDelta.ReasoningDelta -> delta.text.length.toLong()
            is StreamingDelta.MessageDelta -> delta.text.length.toLong()
            is StreamingDelta.ToolCallDelta ->
                delta.callId.length.toLong() + delta.toolName.length.toLong() + delta.argsDelta.length.toLong()
        }
        if (deltaUnits > remaining) return false
        codeUnits += deltaUnits
        return true
    }
    for (delta in existing) {
        if (!add(delta)) return false
    }
    for (delta in incoming) {
        if (!add(delta)) return false
    }
    return true
}

private fun TurnStreamPublishResult.isConfirmed(): Boolean =
    this is TurnStreamPublishResult.Appended || this is TurnStreamPublishResult.DuplicateIdempotent

/**
 * Explicit [TurnStreamSink] and [TurnNotificationCallbacks] adapter for Cloud Backend.
 *
 * Replaces the former TurnStore decorator: stream opening, batched atomic appending, renewal,
 * and lease-fenced closing are driven explicitly by the runtime lifecycle, and notification hook
 * events are produced directly from commit/release facts without reverse-querying PG or Redis.
 */
public class CloudTurnStreaming(
    private val streams: StreamingLogBackend,
    initialHookSink: ((CloudNotificationHookEvent) -> Unit)? = null,
) : TurnStreamSink, TurnNotificationCallbacks, AutoCloseable {
    private val finalMessages = ConcurrentHashMap<Pair<AgentId, TurnLeaseId>, PendingCompletion>()
    private val dedupLock = Any()
    private val emittedCompletions = LinkedHashSet<CompletionDedupKey>()
    @Volatile
    private var hookSink: ((CloudNotificationHookEvent) -> Unit)? = initialHookSink

    public fun setHookSink(sink: ((CloudNotificationHookEvent) -> Unit)?) {
        hookSink = sink
    }

    public fun pendingCompletionCount(): Int = finalMessages.size

    override suspend fun openStream(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream): TurnStreamWriter {
        check(streams.initialize(agentId, stream)) { "Streaming flow ID was already used." }
        return Output(streams, agentId, leaseId, stream)
    }

    override fun onCommitsCommitted(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        revertClock: RevertClock,
        commitIndex: Long,
        commits: List<AgentCommit>,
    ) {
        val key = agentId to leaseId
        if (commits.any { it is Snapshot.PendingTools && it.items.isNotEmpty() }) {
            finalMessages.remove(key)
            return
        }
        val effective = commits.withIndex().filterNot { (_, commit) ->
            commit is CompactionPoint.Repaired ||
                commit is CompactionPoint.Pruned ||
                commit is CompactionPoint.Handoff
        }
        val position = effective.executionPositionInGroup { it.value.commitType } ?: return
        when (val commit = position.value) {
            is AssistantMessage.Final -> {
                finalMessages[key] = PendingCompletion(revertClock, commitIndex, position.index, commit)
            }
            is Completed.Success -> {
                val priorState = effective.lastOrNull { (_, item) ->
                    val type = item.commitType
                    !type.isLifecycleDecision && type in CommitType.StateHistoryCommitTypes
                }
                val finalMessage = priorState?.value as? AssistantMessage.Final
                if (finalMessage != null) {
                    finalMessages[key] = PendingCompletion(revertClock, commitIndex, priorState.index, finalMessage)
                } else {
                    finalMessages.remove(key)
                }
            }
            else -> {
                finalMessages.remove(key)
            }
        }
    }

    public fun onAskUserCreated(agentId: AgentId, revertClock: RevertClock, askId: AskId) {
        hookSink?.invoke(CloudNotificationHookEvent.AskUserCreated(agentId, revertClock, askId))
    }

    override fun onAskUserCreated(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        revertClock: RevertClock,
        askId: AskId,
    ) {
        onAskUserCreated(agentId, revertClock, askId)
    }

    override fun onTurnFailed(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        revertClock: RevertClock,
        error: TurnError,
    ) {
        finalMessages.remove(agentId to leaseId)
        if (error.kind in TerminalErrorKinds) {
            hookSink?.invoke(CloudNotificationHookEvent.TurnFailed(agentId, revertClock, error))
        }
    }

    override fun onTurnReverted(agentId: AgentId, leaseId: TurnLeaseId) {
        finalMessages.remove(agentId to leaseId)
    }

    override fun onTurnCompleted(agentId: AgentId, leaseId: TurnLeaseId) {
        val pending = finalMessages.remove(agentId to leaseId) ?: return
        val dedupKey = CompletionDedupKey(agentId, leaseId, pending.revertClock, pending.commitIndex)
        if (!recordCompletionDedupKey(dedupKey)) return
        hookSink?.invoke(
            CloudNotificationHookEvent.TurnCompleted(
                agentId = agentId,
                revertClock = pending.revertClock,
                commitIndex = pending.commitIndex,
                partIndex = pending.partIndex,
                message = pending.message,
            ),
        )
    }

    override fun onTurnTerminated(agentId: AgentId, leaseId: TurnLeaseId) {
        finalMessages.remove(agentId to leaseId)
    }

    override fun close() {
        finalMessages.clear()
        synchronized(dedupLock) { emittedCompletions.clear() }
    }

    private fun recordCompletionDedupKey(key: CompletionDedupKey): Boolean = synchronized(dedupLock) {
        if (!emittedCompletions.add(key)) return false
        if (emittedCompletions.size > MaxCompletionDedupEntries) {
            val iterator = emittedCompletions.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
        true
    }

    private data class PendingCompletion(
        val revertClock: RevertClock,
        val commitIndex: Long,
        val partIndex: Int,
        val message: AssistantMessage.Final,
    )

    private data class CompletionDedupKey(
        val agentId: AgentId,
        val leaseId: TurnLeaseId,
        val revertClock: RevertClock,
        val headIndex: Long,
    )

    private class FrozenBatch(val startOffset: ULong, val payloads: List<String>)

    // Only renewal can race with the serialized writer. It never touches projection or batch state.
    private class Output(
        @Volatile private var backend: StreamingLogBackend?,
        private val agentId: AgentId,
        private val leaseId: TurnLeaseId,
        override val stream: TurnStream,
    ) : TurnStreamWriter {
        override val renewalIntervalMs: Long? = backend?.renewalIntervalMs
        @Volatile private var missing: Boolean = false
        @Volatile private var renewalStopped: Boolean = false
        private var confirmedOffset: ULong = 0uL
        private var frozenBatch: FrozenBatch? = null
        private val unsentDeltas = mutableListOf<StreamingDelta>()
        private var acceptsProjection: Boolean = true
        private var nextPart = 0u
        private val keyedParts = linkedMapOf<Long, OpenPart>()
        private var unkeyedPart: OpenPart.Text? = null
        private val unkeyedTools = mutableListOf<OpenPart.Tool>()

        override suspend fun publish(event: AgentStreamEvent): TurnStreamPublishResult {
            val store = backend ?: return TurnStreamPublishResult.FencedRejected
            if (missing) return TurnStreamPublishResult.StreamNotRetained
            if (event is AgentStreamEvent.ToolStatusChanged || event is AgentStreamEvent.UnknownItem) {
                return TurnStreamPublishResult.NoDelta
            }
            frozenBatch?.let { frozen ->
                val retry = appendBatch(store, frozen)
                if (!retry.isConfirmed()) {
                    if (retry is TurnStreamPublishResult.UnknownTransportFailure && acceptsProjection) {
                        bufferProjection(event, frozen.startOffset)
                    }
                    return retry
                }
            }
            val deltas = if (acceptsProjection) stopAndClearOnFailure { project(event) } else emptyList()
            val candidate = takeCandidateBatch(deltas) ?: return TurnStreamPublishResult.NoDelta
            val result = sendCandidateBatch(store, candidate)
            return if (deltas.isNotEmpty() || !result.isConfirmed()) result else TurnStreamPublishResult.NoDelta
        }

        override suspend fun retryPending(): TurnStreamPublishResult {
            val store = backend ?: return TurnStreamPublishResult.FencedRejected
            if (missing) return TurnStreamPublishResult.StreamNotRetained
            frozenBatch?.let { return appendBatch(store, it) }
            val candidate = takeCandidateBatch(emptyList()) ?: return TurnStreamPublishResult.NoDelta
            return sendCandidateBatch(store, candidate)
        }

        override fun abandonMissing() {
            missing = true
            renewalStopped = true
            stopAndClear()
        }

        private fun bufferProjection(event: AgentStreamEvent, frozenStartOffset: ULong) {
            val deltas = stopAndClearOnFailure { project(event) }
            if (deltas.isEmpty()) return
            if (canBufferUnsent(unsentDeltas, deltas)) {
                unsentDeltas.addAll(deltas)
                return
            }
            abandonProjection()
            streamingLogger.warn {
                "Streaming output unsent buffer limit exceeded for agent=${agentId.value} " +
                    "lease=${leaseId.value} flow=${stream.flowId} offset=$frozenStartOffset " +
                    "buffered=${unsentDeltas.size} incoming=${deltas.size}; abandoning new projections."
            }
        }

        private fun takeCandidateBatch(current: List<StreamingDelta>): List<StreamingDelta>? {
            if (unsentDeltas.isEmpty()) return current.takeIf(List<StreamingDelta>::isNotEmpty)
            val combined = if (current.isEmpty()) {
                unsentDeltas.toList()
            } else {
                ArrayList<StreamingDelta>(unsentDeltas.size + current.size).apply {
                    addAll(unsentDeltas)
                    addAll(current)
                }
            }
            unsentDeltas.clear()
            return combined
        }

        private suspend fun sendCandidateBatch(
            store: StreamingLogBackend,
            deltas: List<StreamingDelta>,
        ): TurnStreamPublishResult = when (
            val batch = stopAndClearOnFailure { prepareStreamingBatch(stream.streamingCursor(confirmedOffset), deltas) }
        ) {
            is StreamingBatch.Ready -> appendBatch(store, FrozenBatch(confirmedOffset, batch.payloads))
            is StreamingBatch.Rejected -> {
                // The owner reports this once. Never project past a gap in this segment.
                stopAndClear()
                TurnStreamPublishResult.GapOrConflict(batch.reason)
            }
        }

        private fun abandonProjection() {
            acceptsProjection = false
            keyedParts.clear()
            unkeyedPart = null
            unkeyedTools.clear()
        }

        private fun stopAndClear() {
            abandonProjection()
            frozenBatch = null
            unsentDeltas.clear()
        }

        private inline fun <T> stopAndClearOnFailure(block: () -> T): T = try {
            block()
        } catch (failure: Throwable) {
            stopAndClear()
            throw failure
        }

        private suspend fun appendBatch(store: StreamingLogBackend, batch: FrozenBatch): TurnStreamPublishResult = when (
            val result = stopAndClearOnFailure {
                store.appendBatch(agentId, leaseId, stream, batch.startOffset, batch.payloads)
            }
        ) {
            is RedisTurnStreamAppendResult.Appended -> {
                confirmedOffset = result.nextOffset
                frozenBatch = null
                TurnStreamPublishResult.Appended(result.nextOffset)
            }
            is RedisTurnStreamAppendResult.DuplicateIdempotent -> {
                confirmedOffset = result.nextOffset
                frozenBatch = null
                TurnStreamPublishResult.DuplicateIdempotent(result.nextOffset)
            }
            RedisTurnStreamAppendResult.FencedRejected -> {
                backend = null
                stopAndClear()
                TurnStreamPublishResult.FencedRejected
            }
            RedisTurnStreamAppendResult.StreamNotRetained -> {
                abandonMissing()
                streamingLogger.error {
                    "Streaming output not retained for agent=${agentId.value} lease=${leaseId.value} " +
                        "flow=${stream.flowId} offset=${batch.startOffset}."
                }
                TurnStreamPublishResult.StreamNotRetained
            }
            is RedisTurnStreamAppendResult.GapOrConflict -> {
                stopAndClear()
                streamingLogger.error {
                    "Streaming output gap/conflict for agent=${agentId.value} lease=${leaseId.value} " +
                        "flow=${stream.flowId} offset=${batch.startOffset}: ${result.reason}"
                }
                TurnStreamPublishResult.GapOrConflict(result.reason)
            }
            is RedisTurnStreamAppendResult.UnknownTransportFailure -> {
                frozenBatch = batch
                streamingLogger.warn(result.cause) {
                    "Streaming output transport failure for agent=${agentId.value} lease=${leaseId.value} " +
                        "flow=${stream.flowId} offset=${batch.startOffset}; batch frozen for retry."
                }
                TurnStreamPublishResult.UnknownTransportFailure(result.cause)
            }
        }

        override suspend fun renew(): TurnStreamRenewalResult {
            val store = backend ?: return TurnStreamRenewalResult.Unconfirmed()
            if (renewalStopped) return TurnStreamRenewalResult.StreamMissing
            val result = store.renew(agentId, leaseId, stream)
            if (result == TurnStreamRenewalResult.StreamMissing) {
                renewalStopped = true
            }
            return result
        }

        override suspend fun seal(
            expectedState: TurnState.Active,
            nextState: TurnState.Active,
            commitIndex: Long,
            sealedThrough: Long,
        ): TurnStreamSealResult {
            val store = backend ?: return TurnStreamSealResult.FencedRejected
            if (missing) return TurnStreamSealResult.StreamMissing
            if (!acceptsProjection) return TurnStreamSealResult.Rejected("projection_abandoned")
            while (frozenBatch != null || unsentDeltas.isNotEmpty()) {
                val hadFrozen = frozenBatch != null
                val unsentSize = unsentDeltas.size
                when (val retry = retryPending()) {
                    TurnStreamPublishResult.NoDelta -> break
                    is TurnStreamPublishResult.Appended,
                    is TurnStreamPublishResult.DuplicateIdempotent,
                    -> {
                        if (!hadFrozen && unsentDeltas.size == unsentSize) break
                    }
                    TurnStreamPublishResult.FencedRejected -> return TurnStreamSealResult.FencedRejected
                    TurnStreamPublishResult.StreamNotRetained -> return TurnStreamSealResult.StreamMissing
                    is TurnStreamPublishResult.GapOrConflict -> return TurnStreamSealResult.Rejected(retry.reason)
                    is TurnStreamPublishResult.UnknownTransportFailure ->
                        return TurnStreamSealResult.Rejected("unsettled_pending_batch")
                }
            }
            if (!acceptsProjection) return TurnStreamSealResult.Rejected("projection_abandoned")
            val result = store.sealStream(
                agentId = agentId,
                leaseId = leaseId,
                stream = stream,
                expectedState = expectedState,
                nextState = nextState,
                commitIndex = commitIndex,
                sealedThrough = sealedThrough,
                confirmedOffset = confirmedOffset,
            )
            if (result == TurnStreamSealResult.Sealed || result == TurnStreamSealResult.AlreadySealed) {
                backend = null
                renewalStopped = true
                stopAndClear()
            } else if (result == TurnStreamSealResult.StreamMissing) {
                abandonMissing()
            } else if (result == TurnStreamSealResult.FencedRejected) {
                backend = null
                stopAndClear()
            }
            return result
        }

        override suspend fun close() {
            val store = backend ?: return
            backend = null
            stopAndClear()
            store.closeStream(agentId, leaseId, stream)
        }

        private sealed class OpenPart(val partIndex: UInt) {
            sealed class Text(partIndex: UInt) : OpenPart(partIndex) {
                private val slotLengths = mutableMapOf<String, Int>()

                fun append(slot: String, text: String, replacement: Boolean): String? {
                    val length = slotLengths[slot] ?: 0
                    val suffix = if (replacement) text.drop(length) else text
                    slotLengths[slot] = length + suffix.length
                    return suffix.takeIf(String::isNotEmpty)
                }
            }

            class Message(partIndex: UInt, val phase: MessagePhase) : Text(partIndex)
            class Reasoning(partIndex: UInt) : Text(partIndex)

            class Tool(
                partIndex: UInt,
                val callId: String?,
                val name: String,
            ) : OpenPart(partIndex) {
                fun frame(input: String): StreamingDelta.ToolCallDelta =
                    StreamingDelta.ToolCallDelta(partIndex, callId ?: "part-$partIndex", name, input)
            }
        }

        private fun project(event: AgentStreamEvent): List<StreamingDelta> = buildList {
            fun endUnkeyedText() {
                val active = unkeyedPart ?: return
                add(StreamingDelta.PartEnded(active.partIndex))
                unkeyedPart = null
            }
            fun endUnkeyed() {
                val remaining = buildList<OpenPart> {
                    unkeyedPart?.let(::add)
                    addAll(unkeyedTools)
                }.sortedBy { it.partIndex }
                remaining.forEach { add(StreamingDelta.PartEnded(it.partIndex)) }
                unkeyedPart = null
                unkeyedTools.clear()
            }
            fun endAll() {
                val remaining = buildList<OpenPart> {
                    addAll(keyedParts.values)
                    unkeyedPart?.let(::add)
                    addAll(unkeyedTools)
                }.sortedBy { it.partIndex }
                remaining.forEach { add(StreamingDelta.PartEnded(it.partIndex)) }
                keyedParts.clear()
                unkeyedPart = null
                unkeyedTools.clear()
            }
            fun startKeyed(outputIndex: Long, create: (UInt) -> OpenPart): OpenPart? {
                if (outputIndex in keyedParts) return null
                return create(nextPart++).also {
                    keyedParts[outputIndex] = it
                    add(StreamingDelta.PartStarted(it.partIndex))
                }
            }
            fun startUnkeyedText(create: (UInt) -> OpenPart.Text): OpenPart.Text {
                endUnkeyed()
                return create(nextPart++).also {
                    unkeyedPart = it
                    add(StreamingDelta.PartStarted(it.partIndex))
                }
            }
            fun startMessage(outputIndex: Long?, phase: MessagePhase) {
                if (outputIndex != null) {
                    startKeyed(outputIndex) { OpenPart.Message(it, phase) }
                } else {
                    startUnkeyedText { OpenPart.Message(it, phase) }
                }
            }
            fun messageTarget(outputIndex: Long?): OpenPart.Message? =
                if (outputIndex != null) keyedParts[outputIndex] as? OpenPart.Message
                else unkeyedPart as? OpenPart.Message
            fun reasoningTarget(outputIndex: Long?): OpenPart.Reasoning? =
                if (outputIndex != null) keyedParts[outputIndex] as? OpenPart.Reasoning
                else unkeyedPart as? OpenPart.Reasoning
            when (event) {
                is AgentStreamEvent.MessageStarted ->
                    startMessage(event.outputIndex, event.phase ?: MessagePhase.FinalAnswer)
                is AgentStreamEvent.AgentMessageStarted ->
                    startMessage(event.outputIndex, MessagePhase.Commentary)
                is AgentStreamEvent.ReasoningStarted -> {
                    val outputIndex = event.outputIndex
                    val reasoning = if (outputIndex != null) {
                        startKeyed(outputIndex) { OpenPart.Reasoning(it) }
                    } else {
                        startUnkeyedText { OpenPart.Reasoning(it) }
                    } ?: return@buildList
                    event.initialSummary?.takeIf(String::isNotEmpty)?.let {
                        add(StreamingDelta.ReasoningDelta(reasoning.partIndex, it))
                    }
                }
                is AgentStreamEvent.ToolCallStarted -> {
                    val isPendingTool = event.kind in PendingToolStreamKinds && !event.callId.isNullOrBlank()
                    val outputIndex = event.outputIndex
                    val tool = if (outputIndex != null) {
                        if (outputIndex in keyedParts) return@buildList
                        OpenPart.Tool(nextPart++, event.callId, event.name).also {
                            keyedParts[outputIndex] = it
                            add(StreamingDelta.PartStarted(it.partIndex, pendingTool = isPendingTool))
                        }
                    } else {
                        endUnkeyedText()
                        OpenPart.Tool(nextPart++, event.callId, event.name).also {
                            unkeyedTools.add(it)
                            add(StreamingDelta.PartStarted(it.partIndex, pendingTool = isPendingTool))
                        }
                    }
                    add(tool.frame(event.initialInput.orEmpty()))
                }
                is AgentStreamEvent.TextDelta -> messageTarget(event.outputIndex)?.let { target ->
                    target.append(event.slot, event.delta, replacement = false)?.let { text ->
                        add(StreamingDelta.MessageDelta(target.partIndex, target.phase, text))
                    }
                }
                is AgentStreamEvent.TextReplace -> messageTarget(event.outputIndex)?.let { target ->
                    target.append(event.slot, event.text, replacement = true)?.let { text ->
                        add(StreamingDelta.MessageDelta(target.partIndex, target.phase, text))
                    }
                }
                is AgentStreamEvent.ReasoningDelta -> reasoningTarget(event.outputIndex)?.let { target ->
                    target.append(event.slot, event.delta, replacement = false)?.let { text ->
                        add(StreamingDelta.ReasoningDelta(target.partIndex, text))
                    }
                }
                is AgentStreamEvent.ReasoningReplace -> reasoningTarget(event.outputIndex)?.let { target ->
                    target.append(event.slot, event.text, replacement = true)?.let { text ->
                        add(StreamingDelta.ReasoningDelta(target.partIndex, text))
                    }
                }
                is AgentStreamEvent.ToolInputDelta -> {
                    val outputIndex = event.outputIndex
                    val tool = if (outputIndex != null) {
                        (keyedParts[outputIndex] as? OpenPart.Tool)?.takeIf { it.callId == event.slot }
                    } else {
                        unkeyedTools.singleOrNull { it.callId == event.slot }
                    }
                    tool?.let { add(it.frame(event.delta)) }
                }
                is AgentStreamEvent.ItemEnded -> {
                    keyedParts.remove(event.outputIndex)?.let { ended ->
                        add(StreamingDelta.PartEnded(ended.partIndex))
                    }
                }
                AgentStreamEvent.PartEnded -> endAll()
                is AgentStreamEvent.ToolStatusChanged, is AgentStreamEvent.UnknownItem -> Unit
            }
        }
    }
}

/**
 * Live edges supplied directly by the Turn/AskUser producers at commit/release points rather than
 * reconstructed by reverse-querying durable rows on every head update.
 */
public sealed interface CloudNotificationHookEvent {
    public val agentId: AgentId
    public val revertClock: RevertClock
    public val isTerminal: Boolean

    public data class TurnCompleted(
        override val agentId: AgentId,
        override val revertClock: RevertClock,
        public val commitIndex: Long,
        public val partIndex: Int,
        public val message: AssistantMessage.Final? = null,
    ) : CloudNotificationHookEvent {
        override val isTerminal: Boolean get() = true
    }

    public data class AskUserCreated(
        override val agentId: AgentId,
        override val revertClock: RevertClock,
        public val askId: AskId,
    ) : CloudNotificationHookEvent {
        override val isTerminal: Boolean get() = false
    }

    /** Live failure from turn execution. */
    public data class TurnFailed(
        override val agentId: AgentId,
        override val revertClock: RevertClock,
        public val error: TurnError,
    ) : CloudNotificationHookEvent {
        override val isTerminal: Boolean get() = true
    }
}
