package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessUtf8
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputPayload
import io.github.stream29.kodex.openai.LocalShellAction
import io.github.stream29.kodex.openai.LocalShellStatus
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.models.ActiveTextMaxFieldBytes
import io.github.stream29.kodex.rpc.models.ActiveTextMaxFields
import io.github.stream29.kodex.rpc.models.ActiveTextMaxOutputBytes
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.OutputPart
import io.github.stream29.kodex.rpc.models.OutputPresentation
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.concurrent.Volatile

public actual fun CoroutineScope.openHttpOutput(
    agentId: AgentId,
    runtime: AgentBusiness,
    initialSnapshot: AgentStateSnapshot,
    onStateFailure: (Throwable) -> Unit,
): HttpOutput = HttpOutputImpl(this, agentId, runtime, initialSnapshot, onStateFailure)

internal fun CoroutineScope.projectHttpOutput(
    agentId: AgentId, runtime: AgentBusiness, initialSnapshot: AgentStateSnapshot, snapshots: Flow<AgentStateSnapshot>,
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
                    // Withdraw active text preview references when state observation terminates.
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

        // Cancel and remove any slot no longer present or whose TextKey/type changed.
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

        // Preserve exact display order from next.parts while keeping running collectors intact.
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
                    // Clear any replaced prefix in the display stream before new chunks arrive from 0.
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
                            emitDeltaLocked(activeSnapshot, active.slot, chunk)
                            currentEvents?.updateReplay(buildReplayEventsLocked(activeSnapshot))
                        }
                        publishLocked()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Terminal read rejection / non-retained tail: degrade only this preview field.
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
                    if (next.presentation.kind == OutputToolKind.WebSearch && prevTool?.kind == OutputToolKind.WebSearch) {
                        when (next.presentation.status) {
                            "starting" -> events.dispatch(ResponsesStreamEvent.WebSearchCallInProgress(next.presentation.identity ?: "", 0L))
                            "searching" -> events.dispatch(ResponsesStreamEvent.WebSearchCallSearching(next.presentation.identity ?: "", 0L))
                            "completed" -> events.dispatch(ResponsesStreamEvent.WebSearchCallCompleted(next.presentation.identity ?: "", 0L))
                            else -> next.toSyntheticAddedItem(slots)?.let { events.dispatch(ResponsesStreamEvent.OutputItemAdded(0L, it)) }
                        }
                    } else {
                        next.toSyntheticAddedItem(slots)?.let { events.dispatch(ResponsesStreamEvent.OutputItemAdded(0L, it)) }
                    }
                }
            }
            is AgentStateSnapshot.ActiveOutput.Unknown -> {
                val prevUnknown = (previous as? AgentStateSnapshot.ActiveOutput.Unknown)?.presentation
                val diagnostic = next.presentation.diagnostic
                if (prevUnknown != next.presentation && diagnostic != null) {
                    events.dispatch(ResponsesStreamEvent.Other(diagnostic.payload))
                }
            }
            is AgentStateSnapshot.ActiveOutput.Message -> {
                val prevMsg = (previous as? AgentStateSnapshot.ActiveOutput.Message)?.presentation
                if (prevMsg != next.presentation && next.presentation.role != null) {
                    next.toSyntheticAddedItem(slots)?.let { events.dispatch(ResponsesStreamEvent.OutputItemAdded(0L, it)) }
                }
            }
            is AgentStateSnapshot.ActiveOutput.AgentMessage -> {
                val prevAgent = (previous as? AgentStateSnapshot.ActiveOutput.AgentMessage)?.presentation
                if (prevAgent != next.presentation &&
                    next.presentation.author != null && next.presentation.recipient != null
                ) {
                    next.toSyntheticAddedItem(slots)?.let { events.dispatch(ResponsesStreamEvent.OutputItemAdded(0L, it)) }
                }
            }
            is AgentStateSnapshot.ActiveOutput.Reasoning -> Unit
        }
    }

    private fun emitDeltaLocked(
        snapshot: AgentStateSnapshot.ActiveOutput,
        slot: OutputSlot,
        chunk: String,
    ) {
        val events = currentEvents ?: return
        val itemId = snapshot.nonce.toString()
        when (slot) {
            is OutputSlot.MessageContent -> events.dispatch(
                ResponsesStreamEvent.OutputTextDelta(itemId, 0L, slot.contentIndex, chunk),
            )
            is OutputSlot.AgentMessageContent -> events.dispatch(
                ResponsesStreamEvent.OutputTextDelta(itemId, 0L, slot.contentIndex, chunk),
            )
            is OutputSlot.ReasoningSummary -> events.dispatch(
                ResponsesStreamEvent.ReasoningSummaryTextDelta(itemId, 0L, chunk, slot.summaryIndex),
            )
            is OutputSlot.ToolInput -> events.dispatch(
                ResponsesStreamEvent.ToolCallInputDelta(itemId = itemId, callId = slot.inputKey, delta = chunk),
            )
        }
    }

    private fun buildReplayEventsLocked(snapshot: AgentStateSnapshot.ActiveOutput): List<ResponsesStreamEvent> {
        val list = ArrayList<ResponsesStreamEvent>(3)
        snapshot.toSyntheticAddedItem(slots)?.let { item ->
            list.add(ResponsesStreamEvent.OutputItemAdded(0L, item))
        }
        val itemId = snapshot.nonce.toString()
        // For slots whose item representation can't carry empty/uninitialized metadata, emit current text parts.
        if (list.isEmpty()) {
            for (model in slots.values) {
                when (val slot = model.slot) {
                    is OutputSlot.MessageContent -> when (model) {
                        is SlotModel.Text -> if (model.buffer.isNotEmpty()) {
                            list.add(ResponsesStreamEvent.OutputTextDone(itemId, 0L, slot.contentIndex, model.buffer.toString()))
                        }
                        is SlotModel.ImagePlaceholder -> list.add(
                            ResponsesStreamEvent.ContentPartAdded(itemId, 0L, slot.contentIndex, ContentItem.InputImage("")),
                        )
                        else -> Unit
                    }
                    is OutputSlot.AgentMessageContent -> if (model is SlotModel.Text && model.buffer.isNotEmpty()) {
                        list.add(ResponsesStreamEvent.OutputTextDone(itemId, 0L, slot.contentIndex, model.buffer.toString()))
                    }
                    is OutputSlot.ReasoningSummary -> if (model is SlotModel.Text && model.buffer.isNotEmpty()) {
                        list.add(
                            ResponsesStreamEvent.ReasoningSummaryTextDone(itemId, 0L, model.buffer.toString(), slot.summaryIndex),
                        )
                    }
                    is OutputSlot.ToolInput -> if (model is SlotModel.Text && model.buffer.isNotEmpty()) {
                        list.add(ResponsesStreamEvent.ToolCallInputDelta(itemId, slot.inputKey, model.buffer.toString()))
                    }
                }
            }
        }
        if (snapshot is AgentStateSnapshot.ActiveOutput.ToolCall && snapshot.presentation.kind == OutputToolKind.WebSearch) {
            val id = snapshot.presentation.identity ?: ""
            when (snapshot.presentation.status) {
                "starting" -> list.add(ResponsesStreamEvent.WebSearchCallInProgress(id, 0L))
                "searching" -> list.add(ResponsesStreamEvent.WebSearchCallSearching(id, 0L))
                "completed" -> list.add(ResponsesStreamEvent.WebSearchCallCompleted(id, 0L))
            }
        }
        if (snapshot is AgentStateSnapshot.ActiveOutput.Unknown) {
            val diagnostic = snapshot.presentation.diagnostic
            if (diagnostic != null) {
                list.add(ResponsesStreamEvent.Other(diagnostic.payload))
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
        val itemId = snapshot.nonce.toString()
        when (slot) {
            is OutputSlot.MessageContent,
            is OutputSlot.AgentMessageContent -> {
                val index = (slot as? OutputSlot.MessageContent)?.contentIndex
                    ?: (slot as OutputSlot.AgentMessageContent).contentIndex
                dispatch(ResponsesStreamEvent.OutputTextDone(itemId, 0L, index, ""))
            }
            is OutputSlot.ReasoningSummary -> dispatch(
                ResponsesStreamEvent.ReasoningSummaryTextDone(itemId, 0L, "", slot.summaryIndex),
            )
            is OutputSlot.ToolInput -> {
                snapshot.toSyntheticAddedItem(slots)?.let { item ->
                    dispatch(ResponsesStreamEvent.OutputItemAdded(0L, item))
                }
            }
        }
    }

    private fun AgentStateSnapshot.ActiveOutput.toSyntheticAddedItem(
        slotsMap: Map<OutputSlot, SlotModel>,
    ): ResponseItem? = when (this) {
        is AgentStateSnapshot.ActiveOutput.Message -> {
            val role = presentation.role ?: return null
            val maxIdx = slotsMap.keys.filterIsInstance<OutputSlot.MessageContent>()
                .maxOfOrNull { it.contentIndex.toInt() } ?: -1
            val content = if (maxIdx < 0) emptyList() else (0..maxIdx).map { idx ->
                when (val m = slotsMap[OutputSlot.MessageContent(idx.toLong())]) {
                    is SlotModel.ImagePlaceholder -> ContentItem.InputImage("")
                    is SlotModel.Text -> ContentItem.OutputText(m.buffer.toString())
                    else -> ContentItem.OutputText("")
                }
            }
            ResponseItem.Message(id = ResponseItemId(nonce.toString()), role = role, content = content)
        }
        is AgentStateSnapshot.ActiveOutput.AgentMessage -> {
            val author = presentation.author ?: return null
            val recipient = presentation.recipient ?: return null
            val maxIdx = slotsMap.keys.filterIsInstance<OutputSlot.AgentMessageContent>()
                .maxOfOrNull { it.contentIndex.toInt() } ?: -1
            val content = if (maxIdx < 0) emptyList() else (0..maxIdx).map { idx ->
                when (val m = slotsMap[OutputSlot.AgentMessageContent(idx.toLong())]) {
                    is SlotModel.EncryptedPlaceholder -> AgentMessageInputContent.EncryptedContent("")
                    is SlotModel.Text -> AgentMessageInputContent.InputText(m.buffer.toString())
                    else -> AgentMessageInputContent.InputText("")
                }
            }
            ResponseItem.AgentMessage(
                id = ResponseItemId(nonce.toString()),
                author = author,
                recipient = recipient,
                content = content,
            )
        }
        is AgentStateSnapshot.ActiveOutput.Reasoning -> {
            val maxIdx = slotsMap.keys.filterIsInstance<OutputSlot.ReasoningSummary>()
                .maxOfOrNull { it.summaryIndex.toInt() } ?: -1
            val summary = if (maxIdx < 0) emptyList() else (0..maxIdx).map { idx ->
                val m = slotsMap[OutputSlot.ReasoningSummary(idx.toLong())]
                val text = (m as? SlotModel.Text)?.buffer?.toString().orEmpty()
                ReasoningItemReasoningSummary.SummaryText(text)
            }
            ResponseItem.Reasoning(id = ResponseItemId(nonce.toString()), summary = summary)
        }
        is AgentStateSnapshot.ActiveOutput.ToolCall -> {
            val toolInputText = slotsMap.values
                .firstOrNull { it.slot is OutputSlot.ToolInput }
                ?.let { (it as? SlotModel.Text)?.buffer?.toString() }
                .orEmpty()
            val (ns, rawToolName) = splitQualifiedName(presentation.rawName)
            when (presentation.kind) {
                OutputToolKind.Function -> ResponseItem.FunctionCall(
                    id = ResponseItemId(nonce.toString()),
                    name = rawToolName ?: "tool",
                    namespace = ns,
                    arguments = toolInputText,
                    callId = presentation.identity ?: "",
                )
                OutputToolKind.Custom -> ResponseItem.CustomToolCall(
                    id = ResponseItemId(nonce.toString()),
                    status = presentation.status,
                    callId = presentation.identity ?: "",
                    name = rawToolName ?: "tool",
                    namespace = ns,
                    input = toolInputText,
                )
                OutputToolKind.ClientToolSearch -> ResponseItem.ClientToolSearchCall(
                    id = ResponseItemId(nonce.toString()),
                    callId = presentation.identity ?: "",
                    status = presentation.status,
                    arguments = JsonObject(emptyMap()),
                )
                OutputToolKind.ServerToolSearch -> {
                    val paths = presentation.summary
                        ?.takeIf { it.startsWith("Searching cloud tools: ") }
                        ?.removePrefix("Searching cloud tools: ")
                        ?.split(", ")
                        ?.map(::JsonPrimitive)
                    val args = if (paths != null) JsonObject(mapOf("paths" to JsonArray(paths))) else JsonObject(emptyMap())
                    ResponseItem.ServerToolSearchCall(
                        id = presentation.identity?.let(::ResponseItemId),
                        status = presentation.status,
                        arguments = args,
                    )
                }
                OutputToolKind.LocalShell -> ResponseItem.LocalShellCall(
                    id = presentation.identity?.let(::ResponseItemId),
                    callId = presentation.identity,
                    status = LocalShellStatus.entries.firstOrNull {
                        it.name.equals(presentation.status, ignoreCase = true)
                    } ?: LocalShellStatus.InProgress,
                    action = LocalShellAction.Exec(command = emptyList()),
                )
                OutputToolKind.WebSearch -> ResponseItem.WebSearchCall(
                    id = presentation.identity?.let(::ResponseItemId),
                    status = presentation.status,
                )
                OutputToolKind.ImageGeneration -> ResponseItem.ImageGenerationCall(
                    id = presentation.identity?.let(::ResponseItemId),
                    status = presentation.status ?: "streaming",
                    result = "",
                )
                OutputToolKind.FunctionOutput -> ResponseItem.FunctionCallOutput(
                    callId = presentation.identity ?: "",
                    output = FunctionCallOutputPayload.fromText(""),
                )
                OutputToolKind.McpOutput -> ResponseItem.McpToolCallOutput(
                    callId = presentation.identity ?: "",
                    output = CallToolResult(content = emptyList()),
                )
                OutputToolKind.CustomOutput -> ResponseItem.CustomToolCallOutput(
                    callId = presentation.identity ?: "",
                    output = FunctionCallOutputPayload.fromText(""),
                )
                OutputToolKind.ClientToolSearchOutput -> ResponseItem.ClientToolSearchOutput(
                    callId = presentation.identity ?: "",
                    status = presentation.status ?: "streaming",
                    tools = emptyList(),
                )
                OutputToolKind.ServerToolSearchOutput -> ResponseItem.ServerToolSearchOutput(
                    id = presentation.identity?.let(::ResponseItemId),
                    status = presentation.status ?: "streaming",
                    tools = emptyList(),
                )
                OutputToolKind.AdditionalTools -> ResponseItem.AdditionalTools(
                    id = presentation.identity?.let(::ResponseItemId),
                    role = "",
                    tools = emptyList(),
                )
                OutputToolKind.Other -> null
            }
        }
        is AgentStateSnapshot.ActiveOutput.Unknown -> null
    }
}

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class ActiveOutputEventFlow(
    private val stateMutex: Mutex,
) : SharedFlow<ResponsesStreamEvent> {
    @Volatile
    private var latestReplay: List<ResponsesStreamEvent> = emptyList()
    private val subscribers = LinkedHashSet<Channel<ResponsesStreamEvent>>()
    private var closed = false

    override val replayCache: List<ResponsesStreamEvent>
        get() = latestReplay

    fun updateReplay(events: List<ResponsesStreamEvent>) {
        latestReplay = events
    }

    fun dispatch(event: ResponsesStreamEvent) {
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

    override suspend fun collect(collector: FlowCollector<ResponsesStreamEvent>): Nothing {
        val channel = Channel<ResponsesStreamEvent>(capacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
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

private fun splitQualifiedName(rawName: String?): Pair<String?, String?> {
    if (rawName.isNullOrBlank()) return null to null
    val dot = rawName.indexOf('.')
    return if (dot > 0 && dot < rawName.length - 1) {
        rawName.substring(0, dot) to rawName.substring(dot + 1)
    } else {
        null to rawName
    }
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

private fun AgentStateSnapshot.toDisplayState(events: SharedFlow<ResponsesStreamEvent>?): KodexAgentStateValue = when (this) {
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
