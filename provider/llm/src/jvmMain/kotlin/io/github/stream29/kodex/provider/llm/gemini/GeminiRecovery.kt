package io.github.stream29.kodex.provider.llm.gemini

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentcontext.prefix.render.renderBuiltIn
import io.github.stream29.kodex.agentcontext.prefix.contract.ContextScanRejected
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.*
import io.github.stream29.kodex.openai.*
import kotlinx.serialization.json.*
import java.nio.ByteBuffer
import java.security.MessageDigest

internal class GeminiRecovery(
    private val resolveTarget: suspend (String) -> GeminiExecutionTarget?,
    private val tools: List<JsonObject>,
) {
    suspend fun binding(settings: KodexAgentSettings): Binding =
        binding(settings, resolveTarget((settings.runner as AgentRunnerSettings.Gemini).providerConfig.providerId))

    fun tryBindingOrNull(settings: KodexAgentSettings, resolved: GeminiExecutionTarget?): Binding? {
        val config = (settings.runner as AgentRunnerSettings.Gemini).providerConfig
        val target = resolved?.takeIf {
            it.providerId == config.providerId && it.apiKey.isNotBlank() && it.catalogIdentity != null
        } ?: return null
        val row = target.catalogRow(config.model) ?: return null
        if (config.reasoningEffort != null && row.model.availableReasoningEfforts().none { it == config.reasoningEffort }) {
            return null
        }
        return Binding(
            config = config,
            target = target,
            rowSource = row.source,
            effectiveWindow = row.model.effectiveContextWindow()?.takeIf { it > 0L },
            threshold = row.model.compactionThreshold(settings.autoCompactionTokenLimit),
        )
    }

    fun binding(settings: KodexAgentSettings, resolved: GeminiExecutionTarget?): Binding {
        val config = (settings.runner as AgentRunnerSettings.Gemini).providerConfig
        val target = resolved?.takeIf {
            it.providerId == config.providerId && it.apiKey.isNotBlank() && it.catalogIdentity != null
        }
            ?: throw ProviderUnavailableException(config.providerId)
        val row = target.catalogRow(config.model)
            ?: throw ProviderUnavailableException(config.providerId, "Gemini model unavailable. Refresh the catalog or select another model.")
        if (config.reasoningEffort != null && row.model.availableReasoningEfforts().none { it == config.reasoningEffort }) {
            throw ProviderUnavailableException(config.providerId, "Unsupported Gemini thinking level for this model.")
        }
        return Binding(
            config = config,
            target = target,
            rowSource = row.source,
            effectiveWindow = row.model.effectiveContextWindow()?.takeIf { it > 0L },
            threshold = row.model.compactionThreshold(settings.autoCompactionTokenLimit),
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
        return GeminiRecoveryWindow(this, host).run {
            prepare(frontier, settings, binding, context, host.storage.contentHeadAt(frontier))
            primary(trigger)
        }
    }

    val replay: SwitchCodec = object : SwitchCodec {
        override fun canReuseContinuation(source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings) = false
        override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings) = false
        override fun replacement(window: List<AgentCommit>, through: HistoryPosition, target: KodexAgentSettings,
                                 retainedItems: List<CompactionRetainedItem>): CompactionPoint =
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
            if (context == null) {
                val empty = pureHandoffCheckpoint(boundary)
                val plan = SwitchWindowPlan(
                    mode = SwitchWindowMode.ReplaceWindow,
                    boundary = boundary,
                    checkpoint = empty,
                    progressEvidence = SwitchProgressEvidence.Unknown("Gemini workspace context is unavailable."),
                )
                return GeminiPreparedSwitchCodec(this@GeminiRecovery, target, binding, plan, cursor = null)
            }
            val storage = frozen.storage
            val epoch = frozen.frontier.revertClock
            val scope = context.scope(storage, frozen.frontier, target, binding.target)
            val rows = storage.geminiWindow(frozen.replayThrough, epoch, frozen.rows, frozen.settled)
            val full = safeProjection(rows, scope)
            val original = frozen.rows.map { it.commit } + frozen.settled
            val previous = (source.runner as? AgentRunnerSettings.Gemini)?.providerConfig
            val cursor = if (binding.target.store && previous != null && previous.providerId == binding.config.providerId &&
                previous.model == binding.config.model && source.cwd == target.cwd && full != null
            ) geminiCursor(frozen.continuation, scope, rows) else null
            val reusable = cursor != null && safeProjection(rows, scope, cursor.first)?.let(context::fits) == true
            val replayable = full != null && !original.hasUnreplayableRecord() && context.fits(full)
            val plan = when {
                reusable -> SwitchWindowPlan(
                    mode = SwitchWindowMode.ReuseContinuation,
                    boundary = boundary,
                    progressEvidence = SwitchProgressEvidence.Progressable("Gemini continuation verified within capacity."),
                )
                replayable -> SwitchWindowPlan(
                    mode = SwitchWindowMode.ReplayWindow,
                    boundary = boundary,
                    progressEvidence = SwitchProgressEvidence.Progressable("Gemini full window replay fits capacity."),
                )
                else -> {
                    val repaired = CompactionPoint.Repaired(repairWindowForLocalFallback(original))
                    fun fits(point: CompactionPoint) = !listOf(point).hasUnreplayableRecord() &&
                        storage.projectCheckpoint(point, epoch)?.let(context::fits) == true
                    val candidate = if (fits(repaired)) repaired else {
                        val facts = storage.geminiFacts(frozen.replayThrough, epoch, frozen.settled, frozen.rows)
                        facts.pruned(boundary)?.takeIf(::fits) ?: facts.handoff(boundary).takeIf(::fits)
                    }
                    if (candidate != null) {
                        SwitchWindowPlan(
                            mode = SwitchWindowMode.ReplaceWindow,
                            boundary = boundary,
                            checkpoint = candidate,
                            progressEvidence = SwitchProgressEvidence.Progressable("Gemini replacement window fits capacity."),
                        )
                    } else {
                        SwitchWindowPlan(
                            mode = SwitchWindowMode.ReplaceWindow,
                            boundary = boundary,
                            checkpoint = pureHandoffCheckpoint(boundary),
                            progressEvidence = SwitchProgressEvidence.Blocked(GeminiRecoveryBudgetMessage),
                        )
                    }
                }
            }
            return GeminiPreparedSwitchCodec(this@GeminiRecovery, target, binding, plan, cursor?.second.takeIf { reusable })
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
            binding.config.reasoningEffort?.let { put("thinking_level", it.wireName) }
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
        preparedPlan.mode == SwitchWindowMode.ReuseContinuation && continuation == cursor
    override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings) =
        preparedPlan.mode == SwitchWindowMode.ReplayWindow
    override fun replacement(
        window: List<AgentCommit>, through: HistoryPosition, target: KodexAgentSettings,
        retainedItems: List<CompactionRetainedItem>,
    ): CompactionPoint? = preparedPlan.checkpoint

    override fun preparedPlanOrNull(): SwitchWindowPlan = preparedPlan
}

internal class Binding(
    val config: AgentProviderConfig.Gemini,
    val target: GeminiExecutionTarget,
    val rowSource: ModelCatalogRowSource,
    val effectiveWindow: Long?,
    val threshold: Long?,
) {
    fun requireSame(actual: Binding) {
        if (actual.config != config ||
            actual.target.providerId != target.providerId ||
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

    fun fits(input: List<JsonObject>): Boolean = budget == null || cost(input) <= budget

    fun scope(storage: KodexAgentStorage, frontier: MainTrackFrontier, settings: KodexAgentSettings, target: GeminiExecutionTarget): String =
        geminiDigest(sequenceOf(
            "https://generativelanguage.googleapis.com/v1beta/interactions",
            storage.agentId?.value?.toString().orEmpty(), settings.threadId, frontier.revertClock.value.toString(),
            settings.windowId, settings.windowNumber.toString(), settings.cwd.environmentId, settings.cwd.path,
            target.providerId, geminiDigest(sequenceOf(target.apiKey)), target.store.toString(),
            (settings.runner as AgentRunnerSettings.Gemini).providerConfig.model.value,
            system, "{}", // Preserve the original scope slot; effort is per interaction.
            JsonArray(tools).toString(),
        ))
}


private val GeminiCompactionLogger = KotlinLogging.logger {}

internal const val GeminiRecoveryBudgetMessage =
    "Gemini cannot fit the unanswered input and the recorded tool actions. Choose a larger context or reduce the configured prefix/tools."

private data class GeminiRecoveredAction(val fact: String, val result: String?)

private fun AgentCommit.geminiRecoveredAction(position: String): GeminiRecoveredAction? {
    if (this is StableAcpToolCall) {
        return GeminiRecoveredAction(
            "$title [$toolCallId]: ACP status=$status; history $position.",
            summary?.takeIf(String::isNotBlank)?.take(700)?.let { "Result [$toolCallId]: $it" },
        )
    }
    if (this !is AgentCommit.CompletedTool) return null
    fun hosted(name: String, id: ResponseItemId?, status: String?) = GeminiRecoveredAction(
        "$name [${id?.value ?: position}]: status=${status ?: "unknown"}; history $position.", null,
    )
    if (this is StableServerToolSearch) return hosted("tool_search", call.id, call.status)
    if (this is StableWebSearchCall) return hosted("web_search", item.id, item.status)
    if (this is StableImageGenerationCall) return hosted("image_generation", item.id, item.status)
    val items = toResponseHistoryItems()
    val invocation = items.filterIsInstance<ResponseItem.ToolCall>().firstOrNull()
    val name = when (invocation) {
        is ResponseItem.FunctionCall -> invocation.name
        is ResponseItem.CustomToolCall -> invocation.name
        else -> commitType.wireName
    }
    val id = invocation?.callId?.takeIf(String::isNotBlank)
        ?: callId?.takeIf(String::isNotBlank)
        ?: position
    val output = when (val item = items.filterIsInstance<ResponseItem.ToolCallOutput>().firstOrNull()) {
        is ResponseItem.FunctionCallOutput -> item.output
        is ResponseItem.CustomToolCallOutput -> item.output
        else -> null
    }
    val terminal = ((this as? StableSpawnTerminal)?.result as? StableSpawnTerminalResult.Output)?.value
    val status = when {
        this is StableInvalidToolCall -> "rejected before execution"
        terminal != null -> with(terminal) {
            "terminal status=${status ?: "unknown"}, exit=$exitCode, ref=$terminalId"
        }
        output?.success == true -> "completed"
        output?.success == false -> "failure recorded; effects may be unknown"
        else -> "result recorded; success not confirmed"
    }
    val excerpt = when (val body = output?.body) {
        is FunctionCallOutputBody.Text -> body.text.take(700)
        is FunctionCallOutputBody.ContentItems -> buildString {
            for (part in body.items) {
                if (part is FunctionCallOutputContentItem.InputText && length < 700) {
                    if (isNotEmpty()) append('\n')
                    append(part.text.take(700 - length))
                }
            }
        }
        null -> null
    }
    return GeminiRecoveredAction(
        "$name [$id]: $status; history $position.",
        excerpt?.takeIf(String::isNotBlank)?.let { "Result [$id]: $it" },
    )
}

private fun indexed(commits: List<AgentCommit>): List<IndexedAgentCommit> =
    commits.mapIndexed { ordinal, commit -> IndexedAgentCommit(1L, commit, partIndex = ordinal) }

internal fun safeProjection(rows: List<IndexedAgentCommit>, scope: String?, after: HistoryPosition? = null): List<JsonObject>? =
    try {
        projectGeminiHistory(rows, scope, after)
    } catch (_: ReplayProjectionFailure) {
        null
    }

internal suspend fun KodexAgentStorage.geminiSettings(frontier: MainTrackFrontier): KodexAgentSettings =
    getLastCommitsIn(1L..frontier.mainTrackIndex, setOf(CommitType.SnapshotLlmSettings), 1, frontier.revertClock)
        .last().commit as KodexAgentSettings

internal suspend fun KodexAgentStorage.geminiWindow(
    through: Long, epoch: RevertClock, frozen: List<IndexedAgentCommit>? = null,
    settled: List<AgentCommit.CompletedTool> = emptyList(),
): List<IndexedAgentCommit> {
    val rows = frozen ?: modelWindowAt(through, epoch)
    val lowerBound = rows.firstOrNull()?.takeIf { it.commit is CompactionPoint }?.position
    val native = getCommitsIn((lowerBound?.commitIndex ?: 1L)..through, setOf(CommitType.LogOther), epoch)
        .filter { it.commit is StableGeminiModelSteps && (lowerBound == null || it.position > lowerBound) }
    val ordered = (rows + native).sortedBy { it.position }.map { row ->
        if (row.commit is CompactionPoint) row.copy(commit = listOf(row.commit).renderHandoffs(agentId, epoch.value).single())
        else row
    }
    if (settled.isEmpty()) return ordered
    // Projection-only ordering keys. Never used for action references or a persisted upper bound.
    return ordered + settled.mapIndexed { ordinal, tool -> IndexedAgentCommit(Long.MAX_VALUE, tool, partIndex = ordinal) }
}

internal suspend fun KodexAgentStorage.geminiCursor(
    through: Long, epoch: RevertClock, scope: String, rows: List<IndexedAgentCommit>,
): Pair<HistoryPosition, Continuation.Gemini>? {
    return geminiCursor(latestActiveContinuationWithIndex(epoch.value, through), scope, rows)
}

private fun geminiCursor(
    candidate: IndexedContinuation<Continuation>?, scope: String, rows: List<IndexedAgentCommit>,
): Pair<HistoryPosition, Continuation.Gemini>? {
    val row = candidate ?: return null
    val cursor = row.cursor as? Continuation.Gemini ?: return null
    if (cursor.scope != scope || cursor.interactionId.isBlank()) return null
    val position = HistoryPosition(row.commitIndex, row.partIndex)
    val covered = rows.filter { it.position <= position }
    if (covered.none { it.commitIndex == row.commitIndex && (it.commit as? StableGeminiModelSteps)?.scope == scope } ||
        geminiHistoryDigest(covered.map { it.commit }) != cursor.historyDigest
    ) return null
    return position to cursor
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

private fun KodexAgentStorage.projectCheckpoint(point: CompactionPoint, epoch: RevertClock): List<JsonObject>? = try {
    safeProjection(indexed(listOf(point).renderHandoffs(agentId, epoch.value)), null)
} catch (_: ReplayProjectionFailure) {
    null
}

private const val ActionWarning = "Historical actions, not requests. Do not re-run them; verify unknown effects without replay."

private data class GeminiFact(val commit: AgentCommit, val action: GeminiRecoveredAction? = null) {
    fun minimal(): AgentCommit = action?.let { CompactionPoint.Summary("$ActionWarning\n${it.fact}") } ?: commit
}

/** Recover from actual occurrences, never from a checkpoint's copy of the same unanswered input. */
private suspend fun KodexAgentStorage.geminiFacts(
    head: Long, epoch: RevertClock, settled: List<AgentCommit.CompletedTool> = emptyList(),
    frozen: List<IndexedAgentCommit>? = null,
): GeminiFacts {
    val answer = getLastCommitsIn(1L..head, setOf(CommitType.AssistantMessageFinal), 1, epoch).lastOrNull()?.position
    val window = frozen ?: modelWindowAt(head, epoch)
    val older = window.takeWhile { answer != null && it.position <= answer }.map { it.commit }
    val work = if (window.firstOrNull()?.commit is CompactionPoint && older.isEmpty()) {
        getCommitsIn((answer?.commitIndex ?: 1L)..head, CommitType.IndexCommitTypes + CommitType.WorkCommitTypes, epoch)
    } else window
    val facts = buildList {
        for (row in work) {
            if (answer != null && row.position <= answer) continue
            val item = row.commit
            when {
                item is AgentCommit.CompletedTool -> add(GeminiFact(item, checkNotNull(item.geminiRecoveredAction("${row.commitIndex}:${row.partIndex}"))))
                item is IndexEvent.NoSteer.ProgressNote -> if (!item.systemNotice && item.message != "History reverted.") add(GeminiFact(item))
                item is IndexEvent.NoSteer.SubagentCreated -> add(GeminiFact(item.checkpointItem()))
                (item is IndexEvent || item.commitType == CommitType.WorkEvent) && item.toResponseHistoryItems().isNotEmpty() -> add(GeminiFact(item))
                item is AssistantMessage.Commentary -> add(GeminiFact(item))
            }
        }
        for ((index, item) in settled.withIndex()) add(GeminiFact(item, checkNotNull(item.geminiRecoveredAction("settlement ${index + 1}"))))
    }
    // A leading imported checkpoint may have no corresponding local originals.
    val initial = work.firstOrNull { answer == null || it.position > answer }?.commit as? CompactionPoint
    val inherited = if (initial == null) emptyList() else repairWindowForLocalFallback(listOf(initial)).flatMap { item ->
        when (item) {
            is CompactionPoint.Summary -> item.retainedItems + item.copy(retainedItems = emptyList())
            is CompactionPoint -> item.retainedItems
            is IndexEvent, is AgentCommit.CompletedTool -> listOf(item)
            else -> if (item.commitType == CommitType.WorkEvent) listOf(item) else emptyList()
        }
    }.mapIndexed { index, item -> GeminiFact(item, item.geminiRecoveredAction("imported item ${index + 1}")) }
    // Select only older progress. Re-reading the current checkpoint's retained prefix would
    // reintroduce inputs already carried by the ordered suffix, including equal-valued ones.
    val progress = if (answer == null) emptyList() else (if (answer.commitIndex > 1) buildCompactionRetainedItems(answer.commitIndex - 1, epoch) else emptyList())
        .essentialHandoffRetainedItems() + getCommitsIn(answer.commitIndex..answer.commitIndex,
            setOf(CommitType.IndexEventNoSteer), epoch).filter { it.position < answer }
            .mapNotNull { it.commit as? IndexEvent.NoSteer.ProgressNote }.filterNot { it.systemNotice || it.message == "History reverted." }
    return GeminiFacts(older, progress, inherited + facts)
}

private class GeminiFacts(
    private val older: List<AgentCommit>,
    private val progress: List<CompactionRetainedItem>,
    private val work: List<GeminiFact>,
) {
    private val required = work.filterNot { it.commit is AssistantMessage }

    fun recoveryCheckpoint(accept: (CompactionPoint.Summary) -> Boolean): CompactionPoint.Summary? {
        val prefix = required.takeWhile { it.commit is CompactionRetainedItem }.map { it.commit as CompactionRetainedItem }
        val suffix = mutableListOf<String>()
        for (fact in required.drop(prefix.size)) {
            val text = fact.action?.fact ?: fact.commit.summaryText() ?: return null
            suffix += text
        }
        val base = CompactionPoint.Summary((listOf(ActionWarning) + suffix).joinToString("\n"), progress + prefix)
        val minimum = if (accept(base)) base else base.copy(retainedItems = prefix).takeIf(accept) ?: return null
        val excerpts = work.mapNotNull { it.action?.result }
        val details = buildDeterministicPlaintextSummary(older + work.map { it.commit }.filterIsInstance<AssistantMessage>())
        return sequenceOf(excerpts + details, excerpts, excerpts.takeLast(1)).filter { it.isNotEmpty() }.map {
            minimum.copy(cut = minimum.cut.copy(summary = (listOf(minimum.summary) + it).joinToString("\n\n")))
        }.firstOrNull(accept) ?: minimum
    }

    fun pruned(through: HistoryPosition): CompactionPoint.Pruned? {
        val items = buildList<AgentCommit> {
            for (item in repairWindowForLocalFallback(older)) when (item) {
                is AgentCommit.CompletedTool, is UnknownWork -> Unit
                is CompactionPoint.Native, is CompactionPoint.Handoff -> addAll(item.retainedItems)
                else -> add(item)
            }
            work.forEach { add(it.minimal()) }
        }
        if (items.isEmpty()) return null
        return CompactionPoint.Pruned(items + pureHandoffCheckpoint(through))
    }

    fun handoff(through: HistoryPosition): CompactionPoint {
        val items = progress + required.map { it.minimal() }
        return if (items.all { it is CompactionRetainedItem }) {
            pureHandoffCheckpoint(through, items.filterIsInstance<CompactionRetainedItem>())
        } else CompactionPoint.Pruned(items + pureHandoffCheckpoint(through))
    }
}

/** A Summary is text only. Never substitute a description for an inline media part. */
private fun AgentCommit.summaryText(): String? {
    if (this is IndexEvent.NoSteer.ProgressNote) return formatRetainedProgressNote()
    if (this is StableUserMessage && content.any { it is ContentItem.InputImage }) return null
    if (this is IndexEvent.NoSteer.LegacyDeveloperMessage && content.any { it is ContentItem.InputImage }) return null
    val steps = safeProjection(indexed(listOf(this)), null) ?: return null
    val parts = mutableListOf<String>()
    for (step in steps) for (part in step.geminiObjects("content") ?: return null) {
        if (part.geminiString("type") != "text") return null
        parts += part.geminiString("text") ?: return null
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")
}

/** One instance per sampling request. Cursor rejection may advance the fence without changing model input. */
internal class GeminiRecoveryWindow(
    private val recovery: GeminiRecovery,
    private val host: ModelRequest,
) {
    private val fallback = LocalCompactionFallback()
    private lateinit var prepared: Binding
    private lateinit var settings: KodexAgentSettings
    private lateinit var context: RequestContext
    private lateinit var frontier: MainTrackFrontier
    private var through = 0L
    private var rejectedCost: Long? = null

    fun prepare(frontier: MainTrackFrontier, settings: KodexAgentSettings, binding: Binding, context: RequestContext, historyThrough: Long) {
        if (::prepared.isInitialized) {
            if (this.settings.autoCompactionTokenLimit != settings.autoCompactionTokenLimit || this.context != context) {
                throw ProviderUnavailableException(binding.config.providerId, "Gemini request context changed before recovery.")
            }
        } else prepared = binding
        this.settings = settings
        this.context = context
        this.frontier = frontier
        through = historyThrough
    }

    fun rejected(full: List<JsonObject>) {
        rejectedCost = context.cost(full)
    }

    // Strict descent from the last rejection excludes every earlier attempt as well.
    private fun smaller(input: List<JsonObject>) = rejectedCost?.let { context.cost(input) < it } ?: true

    fun checkRetry(full: List<JsonObject>) {
        check(smaller(full)) { "Gemini recovery did not reduce the rejected input. No request was resent." }
    }

    suspend fun preCompact(frontier: MainTrackFrontier): Boolean {
        check(frontier == this.frontier)
        return fallback.tryPreCompaction(host, frontier, { primary(CompactionTrigger.Auto) }, ::primaryFailure)
    }

    suspend fun forced(frontier: MainTrackFrontier, settings: KodexAgentSettings): Boolean {
        check(settings == this.settings)
        if (frontier != this.frontier) {
            // The inner no-ID retry has already fenced and committed the invalidation.
            check(frontier == this.frontier.copy(mainTrackIndex = frontier.mainTrackIndex) && frontier.mainTrackIndex > through)
            this.frontier = frontier
            through = frontier.mainTrackIndex
        }
        return fallback.recoverForced(
            host, frontier,
            primaryCompact = { primary(CompactionTrigger.Auto) }, onPrimaryFailure = ::primaryFailure,
            writeRecovery = ::writeRecovery,
        )
    }

    private fun primaryFailure(failure: Exception) {
        if (failure !is NoGeminiCheckpoint) throw failure
        GeminiCompactionLogger.debug { "No smaller fitting Gemini summary for agent ${host.storage.agentId}." }
    }

    suspend fun primary(trigger: CompactionTrigger): Long = write(null, trigger) ?: throw NoGeminiCheckpoint()

    private suspend fun writeRecovery(stage: LocalCompactionFallbackStage): Boolean =
        write(stage, CompactionTrigger.Auto) != null

    private suspend fun write(stage: LocalCompactionFallbackStage?, trigger: CompactionTrigger): Long? {
        val storage = host.storage
        val epoch = frontier.revertClock
        val next = settings.nextContextWindow()
        suspend fun batch(head: Long): List<AgentCommit>? {
            val facts = storage.geminiFacts(head, epoch)
            fun accepts(point: CompactionPoint): Boolean {
                val input = storage.projectCheckpoint(point, epoch) ?: return false
                return smaller(input) && (stage != null || context.fits(input))
            }
            val point = if (stage == null) facts.recoveryCheckpoint(::accepts) else {
                val position = storage.getLastCommitsIn(head..head, limit = 1, expectedRevertClock = epoch).last().position
                when (stage) {
                    LocalCompactionFallbackStage.PrunedWithHandoff -> facts.pruned(position)
                    LocalCompactionFallbackStage.PureHandoff -> facts.handoff(position)
                    LocalCompactionFallbackStage.None -> error("Missing fallback stage")
                }?.takeIf(::accepts)
            } ?: return null
            return listOfNotNull(point, next, Continuation.Invalid(if (stage == null) "gemini_compaction" else "compaction_fallback"),
                Resume().takeIf { trigger == CompactionTrigger.Auto })
        }
        val initial = batch(through) ?: return null
        suspend fun commit(items: List<AgentCommit>, head: Long): Long {
            host.requireActiveTurn()
            recovery.revalidate(settings, prepared)
            return host.commit(frontier, items, replayThrough = head)
        }
        if (stage == LocalCompactionFallbackStage.PrunedWithHandoff) return commit(initial, through)
        return storage.commitRetainedView(initial, through, epoch, rebuild = { head ->
            through = head
            batch(head) ?: throw NoGeminiCheckpoint()
        }, write = ::commit)
    }
}

private class NoGeminiCheckpoint : IllegalStateException(GeminiRecoveryBudgetMessage)
