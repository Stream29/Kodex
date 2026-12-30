package io.github.stream29.kodex.provider.llm.gemini

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentcontext.prefix.contract.ContextScanRejected
import io.github.stream29.kodex.agentcontext.prefix.render.renderBuiltIn
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.*
import io.github.stream29.kodex.app.settings.contract.GeminiRowFailure
import io.github.stream29.kodex.app.settings.contract.GeminiRowResult
import io.github.stream29.kodex.app.settings.contract.admitGeminiRow
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.provider.llm.acp.hasOpenAcpDispatch
import io.github.stream29.kodex.provider.llm.responses.ReplaySlot
import io.github.stream29.kodex.provider.llm.responses.ResponsesEvidence
import io.github.stream29.kodex.provider.llm.responses.ResponsesWindowTypes
import io.github.stream29.kodex.provider.llm.responses.responsesSlots
import kotlinx.serialization.json.*
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Commit types required for one checkpoint-bounded Gemini window read (projection, cursor, and sampling fence). */
internal val GeminiWindowTypes: Set<CommitType> =
    ResponsesWindowTypes + samplingEvidenceTypes + CommitType.SnapshotAskUser

private val GeminiProjectionCommitTypes: Set<CommitType> =
    CommitType.IndexCommitTypes + CommitType.WorkCommitTypes

private const val GeminiHistoryProjectionVersion = "script-projection-v1"

internal class GeminiRecovery(
    private val resolveTarget: suspend (String) -> GeminiExecutionTarget?,
    private val tools: List<JsonObject>,
) {
    suspend fun binding(settings: KodexAgentSettings): Binding =
        binding(settings, resolveTarget((settings.runner as AgentRunnerSettings.Gemini).providerConfig.value.providerId))

    fun tryBindingOrNull(settings: KodexAgentSettings, resolved: GeminiExecutionTarget?): Binding? {
        val config = (settings.runner as AgentRunnerSettings.Gemini).providerConfig.value
        val target = resolved?.takeIf {
            it.providerId == config.providerId && it.apiKey.isNotBlank() && it.catalogIdentity != null
        } ?: return null
        val row = target.catalogRow(config.model) ?: return null
        val proj = row.effectiveProjection()
        val admitted = when (val result = admitGeminiRow(config, row)) {
            is GeminiRowResult.Admitted -> result.config
            is GeminiRowResult.Rejected -> return null
        }
        return Binding(
            config = admitted,
            target = target,
            rowSource = row.source,
            effectiveWindow = proj.effectiveContextWindow,
            threshold = proj.compactionThreshold,
        )
    }

    fun binding(settings: KodexAgentSettings, resolved: GeminiExecutionTarget?): Binding {
        val config = (settings.runner as AgentRunnerSettings.Gemini).providerConfig.value
        val target = resolved?.takeIf {
            it.providerId == config.providerId && it.apiKey.isNotBlank() && it.catalogIdentity != null
        }
            ?: throw ProviderUnavailableException(config.providerId)
        val row = target.catalogRow(config.model)
            ?: throw ProviderUnavailableException(config.providerId, "Gemini model unavailable. Refresh the catalog or select another model.")
        val proj = row.effectiveProjection()
        val admitted = when (val result = admitGeminiRow(config, row)) {
            is GeminiRowResult.Admitted -> result.config
            is GeminiRowResult.Rejected -> when (result.reason) {
                GeminiRowFailure.ThinkingLevelUnsupported ->
                    throw ProviderUnavailableException(config.providerId, "Unsupported Gemini thinking level for this model.")
            }
        }
        return Binding(
            config = admitted,
            target = target,
            rowSource = row.source,
            effectiveWindow = proj.effectiveContextWindow,
            threshold = proj.compactionThreshold,
        )
    }

    suspend fun revalidate(settings: KodexAgentSettings, expected: Binding) {
        expected.requireSame(binding(settings))
    }

    suspend fun compact(host: ModelRequest, prefix: AgentContextPrefixSource, trigger: CompactionTrigger): Long {
        host.requireActiveTurn()
        val frontier = host.currentFrontier()
        val settings = host.storage.geminiSettings(frontier)
        val binding = binding(settings)
        val context = requestContext(settings, prefix, binding)
        val head = host.storage.contentHeadAt(frontier)
        val window = host.storage.modelWindowAt(TimelineHead(frontier.revertClock, head), GeminiWindowTypes)
        check(!window.samplingEvidence().blocksCompaction) {
            "Cannot compact Gemini window while unconfirmed dispatches or active retries remain."
        }
        return GeminiRecoveryWindow(this, host).run {
            prepare(frontier, settings, binding, context, head, window)
            primary(trigger)
        }
    }

    suspend fun compactManual(host: ModelRequest, prefix: AgentContextPrefixSource): ManualCompactionStepResult {
        host.requireActiveTurn()
        val frontier = host.currentFrontier()
        if (frontier.mainTrackIndex <= 0L) return ManualCompactionStepResult.Unchanged("empty_history")
        val head = host.storage.contentHeadAt(frontier)
        if (head <= 0L) return ManualCompactionStepResult.Unchanged("empty_history")
        val settings = host.storage.geminiSettings(frontier)
        val window = host.storage.modelWindowAt(TimelineHead(frontier.revertClock, head), GeminiWindowTypes)
        if (window.samplingEvidence().blocksCompaction) {
            return ManualCompactionStepResult.Unchanged("blocked_by_sampling")
        }
        val binding = try {
            binding(settings)
        } catch (_: ProviderUnavailableException) {
            return ManualCompactionStepResult.Unchanged("provider_unavailable")
        }
        val context = try {
            requestContext(settings, prefix, binding)
        } catch (rejected: ContextScanRejected) {
            rejected.cause?.let { if (it.isNonSwallowableCompactionControlFailure()) throw it }
            return ManualCompactionStepResult.Unchanged("context_unavailable")
        }
        return try {
            val committed = GeminiRecoveryWindow(this, host).run {
                prepare(frontier, settings, binding, context, head, window)
                manual()
            }
            if (committed != null) {
                ManualCompactionStepResult.Compacted(committed)
            } else {
                ManualCompactionStepResult.Unchanged("no_safe_improvement")
            }
        } catch (unavailable: ProviderUnavailableException) {
            if (host.checkpointCommitEntered) throw unavailable
            ManualCompactionStepResult.Unchanged("provider_unavailable")
        }
    }

    suspend fun maintainContext(
        host: ModelRequest,
        prefix: AgentContextPrefixSource,
        point: AutoMaintenancePoint,
        budget: AutoMaintenanceBudget,
        incomingEvents: List<AgentCommit.Steerable>,
    ): AutoMaintenanceOutcome {
        host.requireActiveTurn()
        val frontier = host.currentFrontier()
        if (frontier.mainTrackIndex <= 0L) return AutoMaintenanceOutcome.NoOp
        val phase = host.storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex)
        if (!phase.allowsCompactionPhase) return AutoMaintenanceOutcome.NoOp
        val head = host.storage.contentHeadAt(frontier)
        if (head <= 0L || budget.handoffWrites >= 2) return AutoMaintenanceOutcome.NoOp
        val window = host.storage.modelWindowAt(TimelineHead(frontier.revertClock, head), GeminiWindowTypes)
        val sampling = window.samplingEvidence()
        if (sampling.blocksCompaction) {
            budget.lastUnconfirmedEvidenceKey = sampling.unconfirmed.sorted().joinToString(",")
            return AutoMaintenanceOutcome.NoOp
        }
        val settings = host.storage.geminiSettings(frontier)
        val providerId = (settings.runner as AgentRunnerSettings.Gemini).providerConfig.value.providerId
        // Never wait for catalog initialization or remote environment online during automatic maintenance.
        val binding = tryBindingOrNull(settings, resolveTarget(providerId)) ?: return AutoMaintenanceOutcome.NoOp
        val context = try {
            requestContext(settings, prefix, binding)
        } catch (rejected: ContextScanRejected) {
            rejected.cause?.let { if (it.isNonSwallowableCompactionControlFailure()) throw it }
            return AutoMaintenanceOutcome.NoOp
        }
        val softLimit = context.budget
        val hardLimit = binding.effectiveWindow
        val rows = window.geminiWindowRows(host.storage.agentId, frontier.revertClock)
        val scope = context.scope(host.storage, frontier, settings, binding, window)
        val full = safeProjection(rows, scope)
        val incomingCost = if (incomingEvents.isNotEmpty()) {
            incomingEvents.sumOf { (it.encodePayloadJson().length.toLong() + 2L) / 3L }
        } else 0L
        val totalCost = full?.let { context.cost(it) + incomingCost }
        val rejected = budget.rejectedCosts[binding.costDomain]
        val overSoft = softLimit != null && totalCost != null && totalCost >= softLimit
        val overHard = totalCost == null || (hardLimit != null && totalCost > hardLimit) ||
            (rejected != null && totalCost >= rejected)
        if (!overSoft && !overHard) return AutoMaintenanceOutcome.NoOp
        val key =
            "${frontier.revertClock.value}:$head:${window.checkpoint?.position}:${point.name}:" +
                "${binding.costDomain}:$softLimit:$hardLimit:$incomingCost:$rejected"
        if (budget.lastNoImprovementKey == key) return AutoMaintenanceOutcome.NoOp
        val recoveryWindow = GeminiRecoveryWindow(this, host, budget).apply {
            prepare(frontier, settings, binding, context, head, window)
        }
        return if (recoveryWindow.preCompact(frontier, incomingCost)) {
            AutoMaintenanceOutcome.Compacted
        } else {
            budget.lastNoImprovementKey = key
            AutoMaintenanceOutcome.NoOp
        }
    }

    val replay: SwitchCodec = object : SwitchCodec {
        override fun canReuseContinuation(source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings) = false
        override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings) = false
        override fun replacement(
            window: List<AgentCommit>, through: HistoryPosition, target: KodexAgentSettings,
            retainedItems: List<CompactionRetainedItem>,
        ): CompactionPoint =
            throw SwitchContextUnavailable("Gemini requires a frozen window and target workspace context.")

        override suspend fun prepare(source: KodexAgentSettings, target: KodexAgentSettings, frozen: FrozenSwitchWindow): SwitchCodec {
            val binding = binding(target)
            val prefix = frozen.prefixSource
            val context = if (prefix == null) null else try {
                requestContext(target, prefix, binding)
            } catch (failure: ContextScanRejected) {
                failure.cause?.let { if (it.isNonSwallowableCompactionControlFailure()) throw it }
                null
            }
            val boundary = frozen.handoffThrough
            val storage = frozen.storage
            val revertClock = frozen.frontier.revertClock
            val modelWindow = frozen.window
            val costContext = context ?: RequestContext(target.instructions, JsonObject(emptyMap()), tools, binding.threshold)
            val scope = costContext.scope(storage, frozen.frontier, target, binding, modelWindow, source.privateInvalidThrough)
            val rows = modelWindow.geminiWindowRows(storage.agentId, revertClock, frozen.settled)
            val full = if (context != null) safeProjection(rows, scope) else null
            // Switches never re-cut on soft thresholds; evaluate against effective hard capacity E.
            val hardLimit = binding.effectiveWindow
            val previous = (source.runner as? AgentRunnerSettings.Gemini)?.providerConfig?.value
            val cursor = if (binding.target.store && previous != null && previous.providerId == binding.config.providerId &&
                previous.model == binding.config.model && source.cwd == target.cwd && full != null
            ) geminiCursor(frozen.continuation, scope, rows) else null
            val fullFits = full != null && costContext.fits(full, hardLimit)
            val reusable = fullFits && cursor != null && costContext.fits(cursor.input, hardLimit)
            val kind = when {
                reusable -> SwitchWindowKind.ReuseContinuation
                fullFits -> SwitchWindowKind.ReplayWindow
                modelWindow.samplingEvidence().blocksCompaction || modelWindow.hasOpenAcpDispatch(source) ->
                    throw SwitchContextUnavailable("Cannot replace a Gemini window with an unresolved dispatch or retry.")
                else -> {
                    val candidate = selectGeminiCheckpoint(
                        evidence = modelWindow.responsesSlots(frozen.settled),
                        pointer = pureHandoffCheckpoint(boundary),
                        context = costContext,
                        agentId = storage.agentId,
                        revertClock = revertClock,
                        currentInput = full,
                        capacity = hardLimit,
                        softLimit = null,
                        rejectedCost = null,
                        mode = GeminiSelectionMode.Forced,
                    ) ?: throw SwitchContextUnavailable(GeminiRecoveryBudgetMessage)
                    SwitchWindowKind.FreshWindow(candidate)
                }
            }
            val plan = SwitchWindowPlan(kind, boundary)
            return GeminiPreparedSwitchCodec(this@GeminiRecovery, target, binding, plan, cursor?.cursor.takeIf { reusable })
        }
    }

    suspend fun requestContext(
        settings: KodexAgentSettings,
        prefix: AgentContextPrefixSource,
        binding: Binding,
    ): RequestContext {
        val system = listOfNotNull(settings.instructions, prefix.resolve(settings).renderBuiltIn())
            .filter { it.isNotBlank() }.joinToString("\n\n")
        val generation = buildJsonObject {
            binding.config.thinkingLevel?.let { put("thinking_level", it.wireName) }
        }
        return RequestContext(system, generation, tools, binding.threshold)
    }
}

internal class GeminiPreparedSwitchCodec(
    private val recovery: GeminiRecovery,
    private val target: KodexAgentSettings,
    private val binding: Binding,
    val preparedPlan: SwitchWindowPlan,
    private val cursor: Continuation.Gemini?,
) : SwitchCodec {
    override suspend fun revalidate() = recovery.revalidate(target, binding)
    override fun canReuseContinuation(source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings) =
        preparedPlan.reusesContinuation && continuation == cursor
    override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings) =
        preparedPlan.kind is SwitchWindowKind.ReplayWindow
    override fun replacement(
        window: List<AgentCommit>, through: HistoryPosition, target: KodexAgentSettings,
        retainedItems: List<CompactionRetainedItem>,
    ): CompactionPoint? = preparedPlan.checkpoint

    override fun preparedPlanOrNull(): SwitchWindowPlan = preparedPlan
}

private fun CatalogModelRow.effectiveProjection(): EffectiveModelProjection =
    projection ?: projectCatalogModelRow(model, source, null, emptyList())

internal class Binding(
    val config: LlmConfig.Gemini,
    val target: GeminiExecutionTarget,
    val rowSource: ModelCatalogRowSource,
    val effectiveWindow: Long?,
    val threshold: Long?,
) {
    val costDomain = MaintenanceCostDomain(
        "gemini", target.providerId, target.privateBindingGeneration, config.model.value, "gemini-chars",
    )

    fun requireSame(actual: Binding) {
        if (actual.config != config ||
            actual.target.providerId != target.providerId ||
            actual.target.privateBindingGeneration != target.privateBindingGeneration ||
            actual.target.catalogIdentity !== target.catalogIdentity ||
            actual.target.apiKey != target.apiKey ||
            actual.target.store != target.store ||
            actual.rowSource != rowSource ||
            actual.effectiveWindow != effectiveWindow ||
            actual.threshold != threshold
        ) throw ProviderUnavailableException(config.providerId, "Gemini binding changed. Refresh the catalog or select another model.")
    }
}

internal data class RequestContext(
    val system: String,
    val generation: JsonObject,
    val tools: List<JsonObject>,
    val budget: Long?,
) {
    fun cost(input: List<JsonObject>): Long {
        val chars = system.length.toLong() + tools.sumOf { it.toString().length.toLong() } +
            input.sumOf { it.toString().length.toLong() }
        return (chars + 2) / 3
    }

    fun fits(input: List<JsonObject>, limit: Long? = budget): Boolean = limit == null || cost(input) <= limit

    fun scope(
        storage: KodexAgentStorage,
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        binding: Binding,
        window: ModelWindow,
        previousInvalidThrough: HistoryPosition? = null,
    ): GeminiReplayScope {
        val target = binding.target
        // Settings disappear from the readable projection. Fence the entire preceding segment first,
        // including A → B → A with the same credentials. Thinking level is not a binding change.
        val discontinuity = window.suffix.lastOrNull { row ->
            val prior = row.commit as? KodexAgentSettings ?: return@lastOrNull false
            val config = (prior.runner as? AgentRunnerSettings.Gemini)?.providerConfig?.value
            config == null || prior.cwd != settings.cwd || config.providerId != target.providerId || config.model != binding.config.model
        }?.position
        val digest = geminiDigest(sequenceOf(
            "https://generativelanguage.googleapis.com/v1beta/interactions",
            storage.agentId?.value?.toString().orEmpty(), settings.threadId, frontier.revertClock.value.toString(),
            settings.windowId, settings.windowNumber.toString(), settings.cwd.environmentId, settings.cwd.path,
            target.providerId, geminiDigest(sequenceOf(target.apiKey)), target.store.toString(),
            target.privateBindingGeneration.orEmpty(), binding.config.model.value,
            system, "{}", // Preserve the original scope slot; effort is per interaction.
            JsonArray(tools).toString(),
            GeminiHistoryProjectionVersion,
        ))
        return GeminiReplayScope(
            digest,
            listOfNotNull(discontinuity, settings.privateInvalidThrough, previousInvalidThrough).maxOrNull(),
            storage.agentId != null && !target.privateBindingGeneration.isNullOrBlank(),
        )
    }
}

internal class GeminiReplayScope(
    val digest: String,
    private val invalidThrough: HistoryPosition?,
    val bound: Boolean,
) {
    fun allows(recorded: String, position: HistoryPosition): Boolean =
        bound && recorded == digest && (invalidThrough == null || position > invalidThrough)
}

private val GeminiCompactionLogger = KotlinLogging.logger {}

internal const val GeminiRecoveryBudgetMessage =
    "Gemini cannot fit the unanswered input and the recorded tool actions. Choose a larger context or reduce the configured prefix/tools."

private enum class GeminiSelectionMode { Soft, Manual, Forced }

private fun isProjectableRetainedItem(item: CompactionRetainedItem): Boolean = try {
    item.toCompactionRetainedResponseHistoryItems().all {
        it is ResponseItem.Message && it.role != MessageRole.Tool
    }
} catch (_: IllegalArgumentException) {
    false
}

private fun geminiWorkSpans(slots: List<ReplaySlot>): List<IntRange> {
    val tools = mutableListOf<IntRange>()
    var start = -1
    var owner: Long? = null
    var lastTool = -1
    fun finish() {
        if (lastTool >= 0) tools += start..lastTool
        start = -1
        owner = null
        lastTool = -1
    }
    for ((i, slot) in slots.withIndex()) {
        when (slot.item) {
            is IndexEvent.NoSteer.ProgressNote, is IndexEvent.NoSteer.SubagentCreated -> continue
            is StableReasoning, is AssistantMessage, is AgentCommit.CompletedTool -> {
                if (lastTool >= 0 && slot.item !is AgentCommit.CompletedTool ||
                    owner != null && slot.generation != null && owner != slot.generation
                ) {
                    finish()
                }
                if (start < 0) start = i
                if (slot.generation != null) owner = slot.generation
                if (slot.item is AgentCommit.CompletedTool) lastTool = i
            }
            else -> finish()
        }
    }
    finish()
    return tools
}

private fun CompactionPoint.forGeminiProjection(
    position: HistoryPosition,
    agentId: AgentId?,
    revertClock: Long,
): CompactionPoint {
    val expanded = expandWindow()
    if (expanded.ambiguous) return this
    val artifact = when (val raw = expanded.artifact) {
        null -> null
        is CompactionPoint.Native -> {
            val summary = if (agentId != null) {
                CompactionPoint.Handoff(position.commitIndex, position.partIndex).render(agentId, revertClock)
            } else {
                "Your context window has been compacted. The preceding messages are selected excerpts from your conversation history.\n\n" +
                    "Earlier private checkpoint content cannot be replayed on this target."
            }
            CompactionPoint.Summary(summary, expanded.history)
        }
        is CompactionPoint.Handoff -> {
            val resolved = agentId
                ?: throw ReplayProjectionFailure(-1, "Handoff projection requires current agentId and revertClock.")
            CompactionPoint.Summary(raw.render(resolved, revertClock), expanded.history)
        }
        is CompactionPoint.Summary -> raw.copy(retainedItems = expanded.history, windowState = null)
        is CompactionPoint.Pruned, is CompactionPoint.Repaired -> error("Unexpected unexpanded container")
    }
    return when {
        expanded.active.isEmpty() -> artifact ?: CompactionPoint.Pruned(emptyList())
        artifact == null -> CompactionPoint.Pruned(expanded.active)
        else -> CompactionPoint.Pruned(listOf(artifact) + expanded.active)
    }
}

private fun projectCheckpointForGemini(
    point: CompactionPoint,
    position: HistoryPosition,
    agentId: AgentId?,
    revertClock: RevertClock,
): List<JsonObject>? = try {
    val projected = point.forGeminiProjection(position, agentId, revertClock.value)
    safeProjection(listOf(IndexedAgentCommit(position.commitIndex, projected, partIndex = position.partIndex)), null)
} catch (_: ReplayProjectionFailure) {
    null
}

private fun selectGeminiCheckpoint(
    evidence: ResponsesEvidence,
    pointer: CompactionPoint.Handoff,
    context: RequestContext,
    agentId: AgentId?,
    revertClock: RevertClock,
    currentInput: List<JsonObject>?,
    capacity: Long?,
    softLimit: Long?,
    rejectedCost: Long?,
    mode: GeminiSelectionMode,
): CompactionPoint? {
    val pointerPosition = HistoryPosition(pointer.throughCommitIndex, pointer.throughPartIndex)
    val currentCost = currentInput?.let(context::cost)
    val needsRepair = currentCost == null || (capacity != null && currentCost > capacity) ||
        (rejectedCost != null && currentCost >= rejectedCost)
    if (mode == GeminiSelectionMode.Soft && !needsRepair &&
        (softLimit == null || currentCost == null || currentCost < softLimit)
    ) return null

    fun lastResort(): CompactionPoint.Handoff? {
        if (!needsRepair) return null
        val input = projectCheckpointForGemini(pointer, pointerPosition, agentId, revertClock) ?: return null
        val cost = context.cost(input)
        return pointer.takeIf { (capacity == null || cost < capacity) && (rejectedCost == null || cost < rejectedCost) }
    }

    if (evidence.ambiguous) return lastResort()
    val split = evidence.split(geminiWorkSpans(evidence.work))
    // Preserve group offsets: even a ciphertext-only reasoning record still occupies its slot.
    val activeItems = split.active.map { item ->
        when (item) {
            is StableReasoning -> item.copy(item = item.item.copy(encryptedContent = null))
            is UnknownWork, is CompactionPoint -> return lastResort()
            else -> item
        }
    }

    if (activeItems.isNotEmpty()) {
        val minimum = CompactionPoint.Pruned(listOf(pointer) + activeItems)
        val input = projectCheckpointForGemini(minimum, pointerPosition, agentId, revertClock) ?: return lastResort()
        val cost = context.cost(input)
        if (capacity != null && cost >= capacity || rejectedCost != null && cost >= rejectedCost) return lastResort()
    }

    var prefix = evidence.prefix(split)
    val unsupported = mutableSetOf<Int>()
    for ((index, item) in prefix.retainedItems.withIndex()) {
        if (!isProjectableRetainedItem(item)) unsupported += index
    }
    if (unsupported.isNotEmpty()) prefix = prefix.excluding(unsupported)

    fun buildCandidate(current: CompactionPrefix): CompactionPoint {
        val state = CompactionWindowState(
            v = 1,
            anchor = current.anchor,
            groups = split.groups,
            privateBinding = null,
            acp = null,
        )
        return if (activeItems.isEmpty()) {
            CompactionPoint.Handoff(
                pointer.throughCommitIndex,
                pointer.throughPartIndex,
                current.retainedItems,
                windowState = state,
            )
        } else {
            val inner = CompactionPoint.Handoff(
                pointer.throughCommitIndex,
                pointer.throughPartIndex,
                current.retainedItems,
            )
            CompactionPoint.Pruned(listOf(inner) + activeItems, windowState = state)
        }
    }

    while (true) {
        val candidate = buildCandidate(prefix)
        val input = projectCheckpointForGemini(candidate, pointerPosition, agentId, revertClock)
        if (input == null) {
            prefix = prefix.retreat(1L) ?: return lastResort()
            continue
        }
        val size = context.cost(input)
        val overCapacity = capacity != null && size >= capacity
        val overSoft = !needsRepair && mode == GeminiSelectionMode.Soft && softLimit != null && size >= softLimit
        val notSmallerThanRejected = rejectedCost != null && size >= rejectedCost
        val noShrink = !needsRepair && currentCost != null && size >= currentCost
        if (!overCapacity && !overSoft && !notSmallerThanRejected && !noShrink) {
            return candidate
        }
        val tokensToDrop = when {
            overCapacity && capacity != null -> size - capacity + 1L
            overSoft && softLimit != null -> (size - softLimit + 1L).coerceAtLeast(1L)
            notSmallerThanRejected && rejectedCost != null -> (size - rejectedCost + 1L).coerceAtLeast(1L)
            noShrink && currentCost != null -> (size - currentCost + 1L).coerceAtLeast(1L)
            else -> 1L
        }
        prefix = prefix.retreat(tokensToDrop) ?: return lastResort()
    }
}

internal fun safeProjection(rows: List<IndexedAgentCommit>, scope: GeminiReplayScope?, after: HistoryPosition? = null): List<JsonObject>? =
    try {
        projectGeminiHistory(rows, scope, after)
    } catch (_: ReplayProjectionFailure) {
        null
    }

internal suspend fun KodexAgentStorage.geminiSettings(frontier: MainTrackFrontier): KodexAgentSettings =
    getLastCommitsIn(1L..frontier.mainTrackIndex, setOf(CommitType.SnapshotLlmSettings), 1, frontier.revertClock)
        .last().commit as KodexAgentSettings

/** Projects one already-loaded checkpoint-bounded [ModelWindow] without extra storage reads. */
internal fun ModelWindow.geminiWindowRows(
    agentId: AgentId?,
    revertClock: RevertClock,
    settled: List<AgentCommit.CompletedTool> = emptyList(),
): List<IndexedAgentCommit> {
    val checkpointRow = checkpoint
    require(checkpointRow == null || checkpointRow.commit is CompactionPoint) {
        "ModelWindow checkpoint must be a CompactionPoint."
    }
    if (checkpointRow != null) {
        require(suffix.all { it.position > checkpointRow.position && it.commit !is CompactionPoint }) {
            "ModelWindow suffix must contain only non-checkpoint parts strictly after checkpoint."
        }
    } else {
        require(suffix.none { it.commit is CompactionPoint }) {
            "ModelWindow suffix must not contain a CompactionPoint."
        }
    }
    val ordered = buildList {
        if (checkpointRow != null) {
            val point = checkpointRow.commit as CompactionPoint
            add(checkpointRow.copy(commit = point.forGeminiProjection(checkpointRow.position, agentId, revertClock.value)))
        }
        for (row in suffix) {
            if (row.commit.commitType in GeminiProjectionCommitTypes || row.commit is StableGeminiModelSteps) {
                add(row)
            }
        }
    }
    if (settled.isEmpty()) return ordered
    // Projection-only ordering keys. Never used for action references or a persisted upper bound.
    return ordered + settled.mapIndexed { ordinal, tool -> IndexedAgentCommit(Long.MAX_VALUE, tool, partIndex = ordinal) }
}

/** Resolves and verifies an active Gemini continuation strictly within this [ModelWindow]. */
internal class GeminiCursorInput(val cursor: Continuation.Gemini, val input: List<JsonObject>)

internal fun ModelWindow.geminiCursor(
    scope: GeminiReplayScope,
    rows: List<IndexedAgentCommit>,
): GeminiCursorInput? {
    val candidate = suffix.lastOrNull { it.commit is Continuation }?.let { row ->
        row.activeContinuationAfter(checkpoint?.position)?.let { active ->
            IndexedContinuation(row.commitIndex, row.partIndex, active)
        }
    }
    return geminiCursor(candidate, scope, rows)
}

private fun geminiCursor(
    candidate: IndexedContinuation<Continuation>?,
    scope: GeminiReplayScope,
    rows: List<IndexedAgentCommit>,
): GeminiCursorInput? {
    val row = candidate ?: return null
    val cursor = row.cursor as? Continuation.Gemini ?: return null
    val position = HistoryPosition(row.commitIndex, row.partIndex)
    if (!scope.allows(cursor.scope, position) || cursor.interactionId.isBlank()) return null
    val covered = rows.filter { it.position <= position }
    val origin = covered.singleOrNull { it.commitIndex == row.commitIndex && it.commit is StableGeminiModelSteps }
        ?: return null
    if (!scope.allows((origin.commit as StableGeminiModelSteps).scope, origin.position) ||
        geminiHistoryDigest(covered.map { it.commit }) != cursor.historyDigest
    ) return null
    // Projection validates round completeness and wire compatibility before exposing the ID.
    return GeminiCursorInput(cursor, safeProjection(rows, scope, position) ?: return null)
}

internal fun geminiHistoryDigest(commits: List<AgentCommit>): String = geminiDigest(commits.asSequence().map {
    Json.encodeToJsonElement(AgentCommit.serializer(), it).canonicalGeminiJson().toString()
})

/** PostgreSQL JSONB can reorder object attributes; array and durable row order remain semantic. */
private fun JsonElement.canonicalGeminiJson(): JsonElement = when (this) {
    is JsonObject -> JsonObject(toSortedMap().mapValues { it.value.canonicalGeminiJson() })
    is JsonArray -> JsonArray(map { it.canonicalGeminiJson() })
    is JsonPrimitive -> this
}

private fun geminiDigest(parts: Sequence<String>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (part in parts) {
        val bytes = part.toByteArray(Charsets.UTF_8)
        digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

/** One instance per sampling request. Cursor rejection may advance the fence without changing model input. */
internal class GeminiRecoveryWindow(
    private val recovery: GeminiRecovery,
    private var host: ModelRequest,
    private val budget: AutoMaintenanceBudget? = null,
) {
    fun rebindHost(host: ModelRequest) {
        this.host = host
    }
    private val fallback = LocalCompactionFallback(budget)
    private lateinit var prepared: Binding
    private lateinit var settings: KodexAgentSettings
    private lateinit var context: RequestContext
    private lateinit var frontier: MainTrackFrontier
    private lateinit var window: ModelWindow
    private var through = 0L
    private var localRejectedCost: Long? = null
    private val rejectedCost: Long? get() = budget?.rejectedCosts?.get(prepared.costDomain) ?: localRejectedCost
    private var writes = budget?.handoffWrites ?: 0

    fun prepare(
        frontier: MainTrackFrontier,
        settings: KodexAgentSettings,
        binding: Binding,
        context: RequestContext,
        historyThrough: Long,
        window: ModelWindow,
    ) {
        if (::prepared.isInitialized) {
            prepared.requireSame(binding)
            if (this.context != context) {
                throw ProviderUnavailableException(binding.config.providerId, "Gemini request context changed before recovery.")
            }
        } else prepared = binding
        this.settings = settings
        this.context = context
        this.frontier = frontier
        this.through = historyThrough
        this.window = window
    }

    fun rejected(full: List<JsonObject>) {
        val ceiling = minOf(rejectedCost ?: Long.MAX_VALUE, context.cost(full))
        localRejectedCost = ceiling
        budget?.rejectedCosts?.set(prepared.costDomain, ceiling)
    }

    fun sendable(input: List<JsonObject>): Boolean =
        context.fits(input, prepared.effectiveWindow) && rejectedCost?.let { context.cost(input) < it } != false

    fun checkRetry(full: List<JsonObject>) {
        check(sendable(full)) { GeminiRecoveryBudgetMessage }
    }

    suspend fun preCompact(frontier: MainTrackFrontier, incomingCost: Long = 0L): Boolean {
        check(frontier == this.frontier)
        return maintain(GeminiSelectionMode.Soft, incomingCost)
    }

    suspend fun forced(frontier: MainTrackFrontier, settings: KodexAgentSettings, window: ModelWindow? = null): Boolean {
        check(settings == this.settings)
        if (frontier != this.frontier) {
            // The inner no-ID retry has already fenced and committed the invalidation.
            check(frontier == this.frontier.copy(mainTrackIndex = frontier.mainTrackIndex) && frontier.mainTrackIndex > through)
            this.frontier = frontier
            through = frontier.mainTrackIndex
        }
        if (window != null) {
            this.window = window
            through = maxOf(through, window.suffix.lastOrNull()?.commitIndex ?: through)
        }
        return maintain(GeminiSelectionMode.Forced)
    }

    private suspend fun maintain(mode: GeminiSelectionMode, incomingCost: Long = 0L): Boolean {
        if (writes >= 2 || window.samplingEvidence().blocksCompaction) return false
        var index: Long? = null
        suspend fun attempt(): Long? = write(mode, incomingCost).also { index = it }
        val changed = fallback.tryPreCompaction(
            host, frontier, ::attempt, ::primaryFailure,
            onUnavailable = { attempt() != null },
        )
        if (!changed) return false
        writes++
        budget?.handoffWrites = writes
        budget?.lastHandoffIndex = index ?: host.currentFrontier().mainTrackIndex
        return true
    }

    private fun primaryFailure(failure: Exception) {
        if (failure !is NoGeminiCheckpoint) throw failure
        GeminiCompactionLogger.debug { "No smaller fitting Gemini checkpoint for agent ${host.storage.agentId}." }
    }

    suspend fun primary(trigger: CompactionTrigger): Long =
        write(if (trigger == CompactionTrigger.Manual) GeminiSelectionMode.Manual else GeminiSelectionMode.Soft)
            ?: throw NoGeminiCheckpoint()

    suspend fun manual(): Long? = try {
        write(GeminiSelectionMode.Manual)
    } catch (_: NoGeminiCheckpoint) {
        null
    }

    private suspend fun write(mode: GeminiSelectionMode, incomingCost: Long = 0L): Long? {
        val storage = host.storage
        val revertClock = frontier.revertClock
        val next = settings.nextContextWindow()
        // A queued steer is not in the frozen window. Reserve room without treating it as delivered.
        val softLimit = context.budget?.minus(incomingCost).takeIf { mode == GeminiSelectionMode.Soft }
        suspend fun batch(head: Long): List<AgentCommit>? {
            if (head <= 0L) return null
            val modelWindow = storage.modelWindowAt(TimelineHead(revertClock, head), GeminiWindowTypes)
            if (modelWindow.samplingEvidence().blocksCompaction) return null
            val position = if (host.settledPendingCommits.isNotEmpty()) {
                HistoryPosition(head + 1L, host.settledPendingCommits.size)
            } else storage.getCommitsIn(head..head, expectedRevertClock = revertClock).last().position
            val evidence = modelWindow.responsesSlots(host.settledPendingCommits)
            val currentInput = safeProjection(
                modelWindow.geminiWindowRows(storage.agentId, revertClock, host.settledPendingCommits),
                context.scope(storage, frontier, settings, prepared, modelWindow),
            )
            val point = selectGeminiCheckpoint(
                evidence = evidence,
                pointer = CompactionPoint.Handoff(position.commitIndex, position.partIndex),
                context = context,
                agentId = storage.agentId,
                revertClock = revertClock,
                currentInput = currentInput,
                capacity = prepared.effectiveWindow,
                softLimit = softLimit,
                rejectedCost = rejectedCost,
                mode = mode,
            ) ?: return null
            return listOfNotNull(
                point,
                next,
                Continuation.Invalid(if (mode == GeminiSelectionMode.Forced) "compaction_fallback" else "gemini_compaction"),
            )
        }
        val initial = batch(through) ?: return null
        suspend fun commit(items: List<AgentCommit>, head: Long): Long {
            host.requireActiveTurn()
            recovery.revalidate(settings, prepared)
            return host.commit(frontier, items, replayThrough = head)
        }
        return try {
            storage.commitRetainedView(initial, through, revertClock, rebuild = { head ->
                through = head
                batch(head) ?: throw NoGeminiCheckpoint()
            }, write = ::commit)
        } catch (failure: NoGeminiCheckpoint) {
            if (mode == GeminiSelectionMode.Forced) null else throw failure
        }
    }
}

private class NoGeminiCheckpoint : IllegalStateException(GeminiRecoveryBudgetMessage)
