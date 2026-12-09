package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessUtf8
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.models.ActiveTextMaxFieldBytes
import io.github.stream29.kodex.rpc.models.ActiveTextMaxFields
import io.github.stream29.kodex.rpc.models.ActiveTextMaxOutputBytes
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.OutputPart
import io.github.stream29.kodex.rpc.models.OutputSlot
import io.github.stream29.kodex.rpc.models.OutputToolKind
import io.github.stream29.kodex.rpc.models.TextKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

public actual fun CoroutineScope.openHttpOutput(
    agentId: AgentId,
    runtime: AgentBusiness,
    initialSnapshot: AgentStateSnapshot,
    onStateFailure: (Throwable) -> Unit,
): HttpOutput = HttpOutputImpl(this, agentId, runtime, initialSnapshot, onStateFailure)

internal fun CoroutineScope.projectHttpOutput(
    agentId: AgentId,
    runtime: AgentBusiness,
    initialSnapshot: AgentStateSnapshot,
    snapshots: Flow<AgentStateSnapshot>,
): HttpOutput = HttpOutputImpl(this, agentId, runtime, initialSnapshot, {}, snapshots)

private class HttpOutputImpl(
    parentScope: CoroutineScope,
    private val agentId: AgentId,
    private val runtime: AgentBusiness,
    initialSnapshot: AgentStateSnapshot,
    private val onStateFailure: (Throwable) -> Unit,
    snapshots: Flow<AgentStateSnapshot> = runtime.getStateFlow(agentId),
) : HttpOutput {
    private sealed interface SlotModel {
        val slot: OutputSlot

        class Text(
            override val slot: OutputSlot,
            val textKey: TextKey,
            val buffer: StringBuilder = StringBuilder(),
            var byteCount: UInt = 0u,
            var unavailable: Boolean = false,
            var job: Job? = null,
        ) : SlotModel

        class ImagePlaceholder(override val slot: OutputSlot) : SlotModel
        class EncryptedPlaceholder(override val slot: OutputSlot) : SlotModel
        class Unavailable(override val slot: OutputSlot) : SlotModel
    }

    private val ownerJob = Job(parentScope.coroutineContext.job)
    private val scope = CoroutineScope(parentScope.coroutineContext + ownerJob)
    private val stateMutex = Mutex()

    @Volatile
    private var closed = false
    private var currentSnapshot: AgentStateSnapshot = initialSnapshot
    private var currentNonce: Long? = null
    private var currentEvents: ActiveOutputEventFlow? = null
    private val slots = LinkedHashMap<OutputSlot, SlotModel>()
    private var totalOutputBytes: UInt = 0u

    private val mutableSnapshot = MutableStateFlow<AgentStateSnapshot>(AgentStateSnapshot.Empty)
    override val snapshot: StateFlow<AgentStateSnapshot> = mutableSnapshot.asStateFlow()

    private val mutableState = MutableStateFlow<AgentStateValue>(AgentStateValue.Empty)
    override val state: StateFlow<AgentStateValue> = mutableState.asStateFlow()

    private val mutablePreview = MutableStateFlow(HttpPreviewState(AgentStateSnapshot.Empty, emptyList()))
    override val preview: StateFlow<HttpPreviewState> = mutablePreview.asStateFlow()

    private val mutableDisplayState = MutableStateFlow<KodexAgentStateValue>(KodexAgentStateValue.Empty)
    override val displayState: StateFlow<KodexAgentStateValue> = mutableDisplayState.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            stateMutex.withLock {
                applySnapshotLocked(initialSnapshot)
            }
            try {
                snapshots.collect { next ->
                    stateMutex.withLock {
                        applySnapshotLocked(next)
                    }
                }
                if (!closed) {
                    val ended = IllegalStateException("Agent state flow ended unexpectedly")
                    detachAllOnFailure()
                    onStateFailure(ended)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (!closed) {
                    detachAllOnFailure()
                    onStateFailure(failure)
                }
            } finally {
                withContext(NonCancellable) {
                    stateMutex.withLock {
                        cancelAllFieldsLocked()
                        currentEvents?.close()
                        currentEvents = null
                    }
                }
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        ownerJob.cancel()
    }

    private suspend fun detachAllOnFailure() {
        withContext(NonCancellable) {
            stateMutex.withLock {
                cancelAllFieldsLocked()
                currentNonce = null
                currentEvents?.close()
                currentEvents = null
                val fallback = currentSnapshot
                if (fallback is AgentStateSnapshot.ActiveOutput) {
                    currentSnapshot = AgentStateSnapshot.RequestStarted
                    publishLocked()
                }
            }
        }
    }

    private fun applySnapshotLocked(next: AgentStateSnapshot) {
        if (closed) return
        val previous = currentSnapshot
        currentSnapshot = next
        if (next !is AgentStateSnapshot.ActiveOutput) {
            cancelAllFieldsLocked()
            currentNonce = null
            currentEvents?.close()
            currentEvents = null
            publishLocked()
            return
        }

        val nonceChanged = next.nonce != currentNonce
        if (nonceChanged) {
            cancelAllFieldsLocked()
            currentEvents?.close()
            currentNonce = next.nonce
            currentEvents = ActiveOutputEventFlow(stateMutex)
        }

        val desired = next.parts.take(ActiveTextMaxFields)
        val desiredKeysBySlot = HashMap<OutputSlot, OutputPart>(desired.size)
        for (part in desired) desiredKeysBySlot[part.slot] = part

        val existingIterator = slots.entries.iterator()
        while (existingIterator.hasNext()) {
            val (slot, model) = existingIterator.next()
            val target = desiredKeysBySlot[slot]
            val keep = when {
                target == null -> false
                model is SlotModel.Text && target is OutputPart.Text -> model.textKey == target.textKey
                model is SlotModel.ImagePlaceholder && target is OutputPart.ImagePlaceholder -> true
                model is SlotModel.EncryptedPlaceholder && target is OutputPart.EncryptedPlaceholder -> true
                model is SlotModel.Unavailable && target is OutputPart.TextUnavailable -> true
                else -> false
            }
            if (!keep) {
                if (model is SlotModel.Text) {
                    model.job?.cancel()
                    model.job = null
                    totalOutputBytes = if (totalOutputBytes >= model.byteCount) totalOutputBytes - model.byteCount else 0u
                    model.buffer.clear()
                    if (!nonceChanged && target !is OutputPart.Text) {
                        currentEvents?.emitResetForSlot(next, slot)
                    }
                }
                existingIterator.remove()
            }
        }

        val reordered = LinkedHashMap<OutputSlot, SlotModel>(desired.size)
        for (part in desired) {
            val kept = slots[part.slot]
            if (kept != null) {
                reordered[part.slot] = kept
            } else {
                val created = when (part) {
                    is OutputPart.Text -> {
                        val model = SlotModel.Text(part.slot, part.textKey)
                        model.job = launchFieldFollower(next.nonce, part.textKey, model)
                        model
                    }
                    is OutputPart.ImagePlaceholder -> SlotModel.ImagePlaceholder(part.slot)
                    is OutputPart.EncryptedPlaceholder -> SlotModel.EncryptedPlaceholder(part.slot)
                    is OutputPart.TextUnavailable -> SlotModel.Unavailable(part.slot)
                }
                reordered[part.slot] = created
                if (!nonceChanged && created is SlotModel.Text) {
                    currentEvents?.emitResetForSlot(next, part.slot)
                }
            }
        }
        slots.clear()
        slots.putAll(reordered)

        if (!nonceChanged && previous is AgentStateSnapshot.ActiveOutput) {
            emitPresentationUpdateLocked(previous, next)
        }
        currentEvents?.updateReplay(buildReplayEventsLocked(next))
        publishLocked()
    }

    private fun launchFieldFollower(nonce: Long, textKey: TextKey, model: SlotModel.Text): Job =
        scope.launch {
            try {
                runtime.followText(agentId, nonce, textKey, 0u).collect { chunk ->
                    if (chunk.isEmpty()) return@collect
                    stateMutex.withLock {
                        if (closed || currentNonce != nonce) return@withLock
                        val active = slots[model.slot] as? SlotModel.Text ?: return@withLock
                        if (active !== model || active.textKey != textKey || active.unavailable) return@withLock
                        val nextBytes = try {
                            BusinessUtf8.advance(active.byteCount, chunk)
                        } catch (_: IllegalArgumentException) {
                            markFieldUnavailableLocked(active)
                            return@withLock
                        }
                        val deltaBytes = nextBytes - active.byteCount
                        if (nextBytes > ActiveTextMaxFieldBytes.toUInt() ||
                            deltaBytes > ActiveTextMaxOutputBytes.toUInt() - totalOutputBytes
                        ) {
                            markFieldUnavailableLocked(active)
                            return@withLock
                        }
                        active.byteCount = nextBytes
                        totalOutputBytes += deltaBytes
                        active.buffer.append(chunk)
                        val activeSnapshot = currentSnapshot as? AgentStateSnapshot.ActiveOutput
                        if (activeSnapshot != null) {
                            emitDeltaLocked(active.slot, chunk)
                            currentEvents?.updateReplay(buildReplayEventsLocked(activeSnapshot))
                        }
                        publishLocked()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                withContext(NonCancellable) {
                    stateMutex.withLock {
                        if (!closed && currentNonce == nonce) {
                            val active = slots[model.slot] as? SlotModel.Text
                            if (active === model && active.textKey == textKey && !active.unavailable) {
                                markFieldUnavailableLocked(active)
                            }
                        }
                    }
                }
            }
        }

    private fun markFieldUnavailableLocked(active: SlotModel.Text) {
        active.unavailable = true
        active.job?.cancel()
        active.job = null
        (currentSnapshot as? AgentStateSnapshot.ActiveOutput)?.let { activeSnapshot ->
            currentEvents?.updateReplay(buildReplayEventsLocked(activeSnapshot))
        }
        publishLocked()
    }

    private fun cancelAllFieldsLocked() {
        for (model in slots.values) {
            if (model is SlotModel.Text) {
                model.job?.cancel()
                model.job = null
                model.buffer.clear()
            }
        }
        slots.clear()
        totalOutputBytes = 0u
    }

    private fun emitPresentationUpdateLocked(
        previous: AgentStateSnapshot.ActiveOutput,
        next: AgentStateSnapshot.ActiveOutput,
    ) {
        val events = currentEvents ?: return
        when (next) {
            is AgentStateSnapshot.ActiveOutput.ToolCall -> {
                val prevTool = (previous as? AgentStateSnapshot.ActiveOutput.ToolCall)?.presentation
                if (prevTool != next.presentation) {
                    val status = next.presentation.status
                    if (prevTool != null &&
                        prevTool.kind == next.presentation.kind &&
                        prevTool.identity == next.presentation.identity &&
                        prevTool.rawName == next.presentation.rawName &&
                        status != null
                    ) {
                        events.dispatch(
                            AgentStreamEvent.ToolStatusChanged(
                                status = status,
                                summary = next.presentation.summary,
                            ),
                        )
                    } else {
                        events.dispatch(next.toToolCallStarted(slots))
                    }
                }
            }
            is AgentStateSnapshot.ActiveOutput.Unknown -> {
                val prevUnknown = (previous as? AgentStateSnapshot.ActiveOutput.Unknown)?.presentation
                if (prevUnknown != next.presentation) {
                    events.dispatch(
                        AgentStreamEvent.UnknownItem(
                            diagnostic = next.presentation.diagnostic?.payload?.toString(),
                        ),
                    )
                }
            }
            is AgentStateSnapshot.ActiveOutput.Message -> {
                val prevMsg = (previous as? AgentStateSnapshot.ActiveOutput.Message)?.presentation
                val role = next.presentation.role
                if (prevMsg != next.presentation && role != null) {
                    events.dispatch(AgentStreamEvent.MessageStarted(role = role.toWireRole()))
                }
            }
            is AgentStateSnapshot.ActiveOutput.AgentMessage -> {
                val prevAgent = (previous as? AgentStateSnapshot.ActiveOutput.AgentMessage)?.presentation
                if (prevAgent != next.presentation) {
                    events.dispatch(
                        AgentStreamEvent.AgentMessageStarted(
                            author = next.presentation.author,
                            recipient = next.presentation.recipient,
                        ),
                    )
                }
            }
            is AgentStateSnapshot.ActiveOutput.Reasoning -> Unit
        }
    }

    private fun emitDeltaLocked(
        slot: OutputSlot,
        chunk: String,
    ) {
        val events = currentEvents ?: return
        when (slot) {
            is OutputSlot.MessageContent -> events.dispatch(
                AgentStreamEvent.TextDelta(slot = slot.contentIndex.toString(), delta = chunk),
            )
            is OutputSlot.AgentMessageContent -> events.dispatch(
                AgentStreamEvent.TextDelta(slot = slot.contentIndex.toString(), delta = chunk),
            )
            is OutputSlot.ReasoningSummary -> events.dispatch(
                AgentStreamEvent.ReasoningDelta(slot = slot.summaryIndex.toString(), delta = chunk),
            )
            is OutputSlot.ToolInput -> events.dispatch(
                AgentStreamEvent.ToolInputDelta(slot = slot.inputKey, delta = chunk),
            )
        }
    }

    private fun buildReplayEventsLocked(snapshot: AgentStateSnapshot.ActiveOutput): List<AgentStreamEvent> {
        val list = ArrayList<AgentStreamEvent>(4)
        when (snapshot) {
            is AgentStateSnapshot.ActiveOutput.Message -> {
                snapshot.presentation.role?.let { role ->
                    list.add(AgentStreamEvent.MessageStarted(role = role.toWireRole()))
                }
            }
            is AgentStateSnapshot.ActiveOutput.AgentMessage -> {
                if (snapshot.presentation.author != null || snapshot.presentation.recipient != null) {
                    list.add(
                        AgentStreamEvent.AgentMessageStarted(
                            author = snapshot.presentation.author,
                            recipient = snapshot.presentation.recipient,
                        ),
                    )
                }
            }
            is AgentStateSnapshot.ActiveOutput.Reasoning -> {
                list.add(AgentStreamEvent.ReasoningStarted())
            }
            is AgentStateSnapshot.ActiveOutput.ToolCall -> {
                list.add(snapshot.toToolCallStarted(slotsMap = emptyMap()))
            }
            is AgentStateSnapshot.ActiveOutput.Unknown -> {
                list.add(
                    AgentStreamEvent.UnknownItem(
                        diagnostic = snapshot.presentation.diagnostic?.payload?.toString(),
                    ),
                )
            }
        }
        for (model in slots.values) {
            when (val slot = model.slot) {
                is OutputSlot.MessageContent -> when (model) {
                    is SlotModel.Text -> if (model.buffer.isNotEmpty()) {
                        list.add(AgentStreamEvent.TextReplace(slot = slot.contentIndex.toString(), text = model.buffer.toString()))
                    }
                    is SlotModel.ImagePlaceholder -> list.add(
                        AgentStreamEvent.TextReplace(slot = slot.contentIndex.toString(), text = "image", isText = false),
                    )
                    is SlotModel.EncryptedPlaceholder -> list.add(
                        AgentStreamEvent.TextReplace(slot = slot.contentIndex.toString(), text = "encrypted", isText = false),
                    )
                    is SlotModel.Unavailable -> Unit
                }
                is OutputSlot.AgentMessageContent -> when (model) {
                    is SlotModel.Text -> if (model.buffer.isNotEmpty()) {
                        list.add(AgentStreamEvent.TextReplace(slot = slot.contentIndex.toString(), text = model.buffer.toString()))
                    }
                    is SlotModel.EncryptedPlaceholder -> list.add(
                        AgentStreamEvent.TextReplace(slot = slot.contentIndex.toString(), text = "encrypted", isText = false),
                    )
                    else -> Unit
                }
                is OutputSlot.ReasoningSummary -> if (model is SlotModel.Text && model.buffer.isNotEmpty()) {
                    list.add(
                        AgentStreamEvent.ReasoningReplace(
                            slot = slot.summaryIndex.toString(),
                            text = model.buffer.toString(),
                        ),
                    )
                }
                is OutputSlot.ToolInput -> if (model is SlotModel.Text && model.buffer.isNotEmpty()) {
                    list.add(AgentStreamEvent.ToolInputDelta(slot = slot.inputKey, delta = model.buffer.toString()))
                }
            }
        }
        return list
    }

    private fun publishLocked() {
        val snap = currentSnapshot
        mutableSnapshot.value = snap
        mutableState.value = snap.toLegacyAgentStateValue()
        val partStates = slots.values.map { model ->
            when (model) {
                is SlotModel.Text -> HttpOutputPartState.Text(
                    slot = model.slot,
                    text = model.buffer.toString(),
                    unavailable = model.unavailable,
                )
                is SlotModel.ImagePlaceholder -> HttpOutputPartState.ImagePlaceholder(model.slot)
                is SlotModel.EncryptedPlaceholder -> HttpOutputPartState.EncryptedPlaceholder(model.slot)
                is SlotModel.Unavailable -> HttpOutputPartState.Text(model.slot, "", unavailable = true)
            }
        }
        mutablePreview.value = HttpPreviewState(snap, partStates)
        mutableDisplayState.value = snap.toDisplayState(currentEvents)
    }

    private fun ActiveOutputEventFlow.emitResetForSlot(
        snapshot: AgentStateSnapshot.ActiveOutput,
        slot: OutputSlot,
    ) {
        when (slot) {
            is OutputSlot.MessageContent -> dispatch(
                AgentStreamEvent.TextReplace(slot = slot.contentIndex.toString(), text = "", isText = true),
            )
            is OutputSlot.AgentMessageContent -> dispatch(
                AgentStreamEvent.TextReplace(slot = slot.contentIndex.toString(), text = "", isText = true),
            )
            is OutputSlot.ReasoningSummary -> dispatch(
                AgentStreamEvent.ReasoningReplace(slot = slot.summaryIndex.toString(), text = ""),
            )
            is OutputSlot.ToolInput -> if (snapshot is AgentStateSnapshot.ActiveOutput.ToolCall) {
                dispatch(snapshot.toToolCallStarted(slots))
            }
        }
    }

    private fun AgentStateSnapshot.ActiveOutput.ToolCall.toToolCallStarted(
        slotsMap: Map<OutputSlot, SlotModel>,
    ): AgentStreamEvent.ToolCallStarted {
        val initialInput = slotsMap.values
            .firstOrNull { it.slot is OutputSlot.ToolInput }
            ?.let { (it as? SlotModel.Text)?.buffer?.toString() }
            ?.takeIf { it.isNotEmpty() }
        return AgentStreamEvent.ToolCallStarted(
            callId = presentation.identity,
            name = presentation.rawName ?: "tool",
            kind = presentation.kind.toWireKind(),
            summary = presentation.summary,
            status = presentation.status,
            initialInput = initialInput,
        )
    }
}

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class ActiveOutputEventFlow(
    private val stateMutex: Mutex,
) : SharedFlow<AgentStreamEvent> {
    @Volatile
    private var latestReplay: List<AgentStreamEvent> = emptyList()
    private val subscribers = LinkedHashSet<Channel<AgentStreamEvent>>()
    private var closed = false

    override val replayCache: List<AgentStreamEvent>
        get() = latestReplay

    fun updateReplay(events: List<AgentStreamEvent>) {
        latestReplay = events
    }

    fun dispatch(event: AgentStreamEvent) {
        if (closed) return
        val iterator = subscribers.iterator()
        while (iterator.hasNext()) {
            val ch = iterator.next()
            if (ch.trySend(event).isClosed) iterator.remove()
        }
    }

    fun close() {
        if (closed) return
        closed = true
        for (ch in subscribers) ch.close()
        subscribers.clear()
    }

    override suspend fun collect(collector: FlowCollector<AgentStreamEvent>): Nothing {
        val channel = Channel<AgentStreamEvent>(capacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val (initial, alreadyClosed) = stateMutex.withLock {
            val snap = latestReplay
            if (!closed) subscribers.add(channel)
            snap to closed
        }
        try {
            for (ev in initial) collector.emit(ev)
            if (!alreadyClosed) {
                for (ev in channel) collector.emit(ev)
            }
            awaitCancellation()
        } finally {
            withContext(NonCancellable) {
                stateMutex.withLock {
                    subscribers.remove(channel)
                }
            }
            channel.close()
        }
    }
}

private fun MessageRole.toWireRole(): String = when (this) {
    MessageRole.User -> "user"
    MessageRole.Developer -> "developer"
    MessageRole.Assistant -> "assistant"
    MessageRole.Tool -> "tool"
}

private fun OutputToolKind.toWireKind(): String? = when (this) {
    OutputToolKind.Function -> "function"
    OutputToolKind.Custom -> "custom"
    OutputToolKind.ClientToolSearch -> "client_tool_search"
    OutputToolKind.ServerToolSearch -> "server_tool_search"
    OutputToolKind.LocalShell -> "local_shell"
    OutputToolKind.WebSearch -> "web_search"
    OutputToolKind.ImageGeneration -> "image_generation"
    OutputToolKind.FunctionOutput -> "function_output"
    OutputToolKind.McpOutput -> "mcp_output"
    OutputToolKind.CustomOutput -> "custom_output"
    OutputToolKind.ClientToolSearchOutput -> "client_tool_search_output"
    OutputToolKind.ServerToolSearchOutput -> "server_tool_search_output"
    OutputToolKind.AdditionalTools -> "additional_tools"
    OutputToolKind.Other -> null
}

internal fun AgentStateSnapshot.toLegacyAgentStateValue(): AgentStateValue = when (this) {
    AgentStateSnapshot.Empty -> AgentStateValue.Empty
    AgentStateSnapshot.UserMessage -> AgentStateValue.UserMessage
    AgentStateSnapshot.AssistantMessage -> AgentStateValue.AssistantMessage
    is AgentStateSnapshot.ToolPending -> AgentStateValue.ToolPending(events)
    AgentStateSnapshot.ToolCompleted -> AgentStateValue.ToolCompleted
    AgentStateSnapshot.ExternalWrite -> AgentStateValue.ExternalWrite
    AgentStateSnapshot.Compacting -> AgentStateValue.Compacting
    AgentStateSnapshot.RequestStarted -> AgentStateValue.RequestResponse.Started
    is AgentStateSnapshot.ActiveOutput.Message -> AgentStateValue.RequestResponse.Message(nonce)
    is AgentStateSnapshot.ActiveOutput.AgentMessage -> AgentStateValue.RequestResponse.AgentMessage(nonce)
    is AgentStateSnapshot.ActiveOutput.Reasoning -> AgentStateValue.RequestResponse.Reasoning(nonce)
    is AgentStateSnapshot.ActiveOutput.ToolCall -> AgentStateValue.RequestResponse.ToolCall(nonce)
    is AgentStateSnapshot.ActiveOutput.Unknown -> AgentStateValue.RequestResponse.Unknown(nonce)
}

private fun AgentStateSnapshot.toDisplayState(events: SharedFlow<AgentStreamEvent>?): KodexAgentStateValue = when (this) {
    AgentStateSnapshot.Empty -> KodexAgentStateValue.Empty
    AgentStateSnapshot.UserMessage -> KodexAgentStateValue.UserMessage
    AgentStateSnapshot.AssistantMessage -> KodexAgentStateValue.AssistantMessage
    is AgentStateSnapshot.ToolPending -> KodexAgentStateValue.ToolPending(this.events)
    AgentStateSnapshot.ToolCompleted -> KodexAgentStateValue.ToolCompleted
    AgentStateSnapshot.ExternalWrite -> KodexAgentStateValue.ExternalWrite
    AgentStateSnapshot.Compacting -> KodexAgentStateValue.Compacting
    AgentStateSnapshot.RequestStarted -> KodexAgentStateValue.RequestResponse.Started
    is AgentStateSnapshot.ActiveOutput.Message ->
        KodexAgentStateValue.RequestResponse.Message(checkNotNull(events))
    is AgentStateSnapshot.ActiveOutput.AgentMessage ->
        KodexAgentStateValue.RequestResponse.AgentMessage(checkNotNull(events))
    is AgentStateSnapshot.ActiveOutput.Reasoning ->
        KodexAgentStateValue.RequestResponse.Reasoning(checkNotNull(events))
    is AgentStateSnapshot.ActiveOutput.ToolCall ->
        KodexAgentStateValue.RequestResponse.ToolCall(checkNotNull(events))
    is AgentStateSnapshot.ActiveOutput.Unknown ->
        KodexAgentStateValue.RequestResponse.Unknown(checkNotNull(events))
}
