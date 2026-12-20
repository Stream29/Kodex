package io.github.stream29.kodex.agentstate.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation

import io.github.stream29.kodex.agentstorage.contract.ext.*

import io.github.stream29.kodex.agentcontext.prefix.render.render
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstate.tool.toPendingToolDraft
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.ext.commitRetainedView
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import kotlinx.serialization.json.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.TimeSource

/** Native Gemini driver. [localTools] supplies only the existing local settlement operations. */
public class GeminiLlmProvider(
    private val resolveTarget: suspend (String) -> GeminiExecutionTarget?,
    toolSpecs: List<ToolSpec>,
    private val prefixSource: AgentContextPrefixSource,
    private val localTools: AgentLlmProvider,
    private val clock: Clock = Clock.System,
) : AgentLlmProvider {
    private val client = GeminiInteractionsClient()
    private val tools = toolSpecs.mapNotNull(::geminiTool)
    private val toolNames = tools.mapNotNull { it.geminiString("name") }.toSet()

    override val switchCodec: SwitchCodec = object : SwitchCodec {
        // Preserve an unchanged runtime binding. Ordinary sampling still verifies the complete
        // scope and history digest, including provider-catalog edits made outside this queue.
        override fun canReuseContinuation(
            source: KodexAgentSettings,
            continuation: Continuation,
            target: KodexAgentSettings,
        ): Boolean = continuation is Continuation.Gemini &&
            source.runner.providerConfig == target.runner.providerConfig && source.cwd == target.cwd

        override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean {
            if (window.hasUnreplayableRecord()) return false
            val input = safeProjection(indexed(window.withoutHandoffs()), null) ?: return false
            return RequestContext(target.instructions, buildJsonObject {}, tools, target.autoCompactionTokenLimit).fits(input)
        }
    }

    override suspend fun requestLlm(host: ProviderHost, turn: ProviderTurn, prefix: AgentContextPrefixSource): RequestFinish {
        if (host.hasValidPreemptingControl()) return RequestFinish.Deferred
        var attempted = false
        var preCompactionAttempted = false
        var preCompactionPrimaryFailed = false
        var forcedPrimaryAttempted = false
        var fallbackStage = LocalCompactionFallbackStage.None
        while (true) {
            host.requireActiveTurn()
            var frontier = host.currentFrontier()
            val storage = host.storage
            val settings = storage.geminiSettings(frontier)
            val historyThrough = storage.geminiContentHead(frontier)
            var replayThrough = historyThrough
            val binding = binding(settings)
            val initialRetries = storage.assessSamplingRecovery(
                frontier, if (binding.target.store) RemoteEffectMutability.Stateful else RemoteEffectMutability.Pure,
                SAMPLING_MAX_RECOVERY_RETRIES,
            ).requireRetries("Gemini")
            val context = requestContext(settings, prefix, binding)
            val rows = storage.geminiWindow(historyThrough, frontier.revertClock)
            val scope = context.scope(storage, frontier, settings, binding.target)
            val full = safeProjection(rows, scope)
            suspend fun commitLocalFallback(targetFrontier: MainTrackFrontier, targetSettings: KodexAgentSettings): Boolean {
                if (fallbackStage == LocalCompactionFallbackStage.PureHandoff) return false
                host.requireActiveTurn()
                val fallbackHead = storage.geminiContentHead(targetFrontier)
                val through = storage.getLastCommitsIn(
                    fallbackHead..fallbackHead, limit = 1, expectedRevertClock = targetFrontier.revertClock,
                ).lastOrNull()?.position ?: return false
                val window = storage.modelWindowAt(fallbackHead, targetFrontier.revertClock).map { it.commit }
                val pruned = if (fallbackStage == LocalCompactionFallbackStage.None) {
                    pruneWindowWithHandoff(window, through)?.takeIf { candidate ->
                        safeProjection(indexed(listOf(candidate).withoutHandoffs()), null) != null
                    }
                } else {
                    null
                }
                val checkpoint: CompactionPoint = if (pruned != null) {
                    fallbackStage = LocalCompactionFallbackStage.PrunedWithHandoff
                    pruned
                } else {
                    fallbackStage = LocalCompactionFallbackStage.PureHandoff
                    val retained = try {
                        storage.buildCompactionRetainedItems(fallbackHead, targetFrontier.revertClock)
                            .essentialHandoffRetainedItems()
                    } catch (failure: Exception) {
                        if (failure.isNonSwallowableCompactionControlFailure()) throw failure
                        GeminiCompactionLogger.warn(failure) {
                            "Failed to build retained items for Gemini pure Handoff fallback (agent=${storage.agentId}); continuing without retained items."
                        }
                        emptyList()
                    }
                    pureHandoffCheckpoint(through, retained)
                }
                val batch = listOf(
                    checkpoint,
                    targetSettings.nextContextWindow(),
                    Continuation.Invalid("compaction_fallback"),
                    Resume(),
                )
                if (checkpoint is CompactionPoint.Handoff) {
                    storage.commitRetainedView(batch, fallbackHead, targetFrontier.revertClock) { commits, head ->
                        host.commit(targetFrontier, commits, replayThrough = head)
                    }
                } else {
                    host.commit(targetFrontier, batch, replayThrough = fallbackHead)
                }
                return true
            }
            suspend fun recoverForced(targetFrontier: MainTrackFrontier, targetSettings: KodexAgentSettings): Boolean {
                preCompactionAttempted = true
                if (!preCompactionPrimaryFailed && !forcedPrimaryAttempted &&
                    fallbackStage == LocalCompactionFallbackStage.None
                ) {
                    forcedPrimaryAttempted = true
                    try {
                        compact(host, prefix, CompactionTrigger.Auto, CompactionReason.ContextLimit, CompactionPhase.MidTurn)
                        return true
                    } catch (compactionFailure: Exception) {
                        if (compactionFailure.isNonSwallowableCompactionControlFailure()) throw compactionFailure
                        GeminiCompactionLogger.warn(compactionFailure) {
                            "Primary Gemini compaction failed (agent=${storage.agentId}); falling back to local window compaction."
                        }
                    }
                }
                return commitLocalFallback(targetFrontier, targetSettings)
            }
            if (full == null) {
                check(recoverForced(frontier, settings)) { GeminiRecoveryBudgetMessage }
                continue
            }
            if (!context.fits(full) && !preCompactionAttempted) {
                preCompactionAttempted = true
                try {
                    compact(host, prefix, CompactionTrigger.Auto, CompactionReason.ContextLimit, CompactionPhase.MidTurn)
                    forcedPrimaryAttempted = true
                    continue
                } catch (compactionFailure: Exception) {
                    if (compactionFailure.isNonSwallowableCompactionControlFailure()) throw compactionFailure
                    preCompactionPrimaryFailed = true
                    GeminiCompactionLogger.warn(compactionFailure) {
                        "Best-effort Gemini pre-compaction failed (agent=${storage.agentId}); continuing with uncompacted context."
                    }
                }
            }
            if (full.isEmpty()) return if (attempted) RequestFinish.Finish else RequestFinish.Skipped
            val candidate = if (binding.target.store)
                storage.geminiCursor(historyThrough, frontier.revertClock, scope, rows) else null
            var previous = candidate?.second?.interactionId
            var input = candidate?.let { (position, _) -> safeProjection(rows, scope, after = position) }
                ?.takeIf { it.isNotEmpty() } ?: full.also { previous = null }
            val logicalId = UUID.randomUUID().toString()
            val startedAt = clock.now().toString()
            val mark = TimeSource.Monotonic.markNow()
            fun receipt(outcome: String) = TokenCountDiagnostics(
                turnId = settings.turnId, windowId = settings.windowId, requestedModel = binding.config.model.value,
                responses = ResponsesRequestDiagnostics(
                    logicalId, binding.target.providerId, startedAt, mark.elapsedNow().inWholeNanoseconds,
                    "Gemini:$outcome", emptyList(),
                ),
            )
            if (host.hasValidPreemptingControl()) return if (attempted) RequestFinish.Continue else RequestFinish.Deferred
            host.requireActiveTurn()
            host.commit(frontier, listOf(StableResponsesObservation(receipt("DispatchPending"))), replayThrough = replayThrough)
            attempted = true
            var exposedText = false
            val response = try {
                host.withStreamingOutput {
                    while (true) {
                        host.requireActiveTurn()
                        try {
                            val result = client.create(
                                apiKey = binding.target.apiKey, model = binding.config.model.value,
                                input = input, previousInteractionId = previous, store = binding.target.store,
                                systemInstruction = context.system, tools = tools, generationConfig = context.generation,
                                stream = true,
                            ) { delta ->
                                if (!exposedText) emit(AgentStreamEvent.MessageStarted())
                                exposedText = true
                                emit(AgentStreamEvent.TextDelta(delta = delta))
                            }
                            if (exposedText) emit(AgentStreamEvent.PartEnded)
                            return@withStreamingOutput result
                        } catch (failure: GeminiInteractionsException) {
                            if (failure.kind != GeminiInteractionsErrorKind.PREVIOUS_INTERACTION_REJECTED ||
                                previous == null || exposedText
                            ) throw failure
                            // The service explicitly rejected the previous ID. Retire it durably
                            // before the only ID-less retry, so a cold restart cannot reuse it.
                            val invalidated = host.commit(
                                frontier, listOf(Continuation.Invalid("gemini_id_rejected")), replayThrough = replayThrough,
                            )
                            val current = host.currentFrontier()
                            val expected = frontier.copy(mainTrackIndex = invalidated)
                            if (current != expected) {
                                throw MainTrackFrontierMismatchException(expected.turnClock, expected.mainTrackIndex, current)
                            }
                            frontier = current
                            // The fenced write only retired the cursor; the sampled history is unchanged.
                            // Advance to that commit, not to a fresh head that may contain new input.
                            replayThrough = invalidated
                            previous = null
                            input = full
                        }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("Gemini sampling did not return a response.")
                }
            } catch (failure: GeminiInteractionsException) {
                if (failure.kind == GeminiInteractionsErrorKind.OUTCOME_UNKNOWN || exposedText) throw failure
                host.commit(frontier, listOf(StableResponsesObservation(receipt("Rejected"))), replayThrough = replayThrough)
                if (failure.kind != GeminiInteractionsErrorKind.CONTEXT_WINDOW_EXCEEDED) throw failure
                if (recoverForced(frontier, settings)) {
                    continue
                }
                throw failure
            }
            val requiresTools = response.status == GeminiInteractionsStatus.REQUIRES_ACTION
            val projected = projectGeminiResponse(response.steps, scope, requiresTools)
            val drafts = projected.calls.map { call ->
                // Never dispatch an unadvertised local action from a provider response.
                require(when (call) {
                    is ResponseItem.FunctionCall -> call.name in toolNames
                    is ResponseItem.CustomToolCall -> call.name == ApplyPatchTools.Name && call.name in toolNames
                    is ResponseItem.ClientToolSearchCall -> false
                }) { "Gemini returned an unadvertised local tool." }
                call.toPendingToolDraft()
            }
            val cursor = response.id?.takeIf { binding.target.store }?.let {
                Continuation.Gemini(it, scope, geminiHistoryDigest(rows.map { row -> row.commit } +
                    projected.commits.filterNot { item -> item is Completed }))
            } ?: Continuation.Invalid("gemini_local_replay")
            val usage = response.usage
            val tokens = usage?.totalTokens ?: 0
            val meta = LlmRequestMeta.Response(
                totalTokens = tokens,
                elapsedNanoseconds = mark.elapsedNow().inWholeNanoseconds.coerceAtLeast(1),
                outputTokens = usage?.totalOutputTokens ?: 0,
                usage = usage?.let {
                    TokenUsage(
                        it.totalInputTokens ?: 0, it.totalOutputTokens ?: 0, tokens,
                        TokenUsageInputDetails(cachedTokens = it.totalCachedTokens),
                        TokenUsageOutputDetails(reasoningTokens = it.totalThoughtTokens),
                    )
                },
                diagnostics = receipt("Success"),
                retries = initialRetries,
                contextWindowTokens = binding.model?.contextWindow?.takeIf { it > 0 },
            )
            val batch = projected.commits + listOf(meta, cursor)
            try {
                host.commitModelResponse(frontier, batch, drafts.takeIf { it.isNotEmpty() }, replayThrough = replayThrough)
            } catch (failure: Exception) {
                if (failure.isProviderWriteOwnershipLost() || failure is MainTrackFrontierMismatchException) throw failure
                val observed = try {
                    storage.getCommitsIn(
                        (replayThrough + 1)..Long.MAX_VALUE, setOf(CommitType.LogProviderRequest), frontier.revertClock,
                    ).singleOrNull { (it.commit as? LlmRequestMeta.Response)?.diagnostics?.responses?.logicalRequestId == logicalId }
                        ?: error("No matching durable Gemini response receipt is visible.")
                } catch (readFailure: Exception) {
                    if (readFailure.isProviderWriteOwnershipLost()) throw readFailure
                    failure.addSuppressed(readFailure)
                    throw RecoverableTurnInterruptionException(
                        "Gemini request $logicalId completed remotely but its local commit could not be confirmed.",
                        failure,
                    )
                }
                val actual = host.currentFrontier()
                if (actual != frontier.copy(mainTrackIndex = observed.commitIndex)) {
                    throw MainTrackFrontierMismatchException(frontier.turnClock, observed.commitIndex, actual)
                }
            }
            return if (requiresTools) RequestFinish.Continue else RequestFinish.Finish
        }
    }

    override suspend fun compact(
        host: ProviderHost,
        prefix: AgentContextPrefixSource,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Long {
        host.requireActiveTurn()
        val frontier = host.currentFrontier()
        val settings = host.storage.geminiSettings(frontier)
        val through = host.storage.geminiContentHead(frontier)
        val context = requestContext(settings, prefix, binding(settings))
        val checkpoint = checkNotNull(recoveryCheckpoint(
            host.storage, through, frontier.revertClock, context,
        )) { GeminiRecoveryBudgetMessage }
        return host.storage.commitRetainedView(listOfNotNull(
            checkpoint, settings.nextContextWindow(), Continuation.Invalid("gemini_compaction"),
            Resume().takeIf { trigger == CompactionTrigger.Auto },
        ), through, frontier.revertClock, { context.validateCheckpoint(it) }) { batch, head ->
            host.commit(frontier, batch, replayThrough = head)
        }
    }

    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Long =
        localTools.completeToolCall(host, completed)

    private suspend fun binding(settings: KodexAgentSettings): Binding {
        val config = (settings.runner as AgentRunnerSettings.Gemini).providerConfig
        val target = resolveTarget(config.providerId)?.takeIf { it.providerId == config.providerId && it.apiKey.isNotBlank() }
            ?: throw ProviderUnavailableException(config.providerId)
        val model = target.baseModels?.let {
            exactModelOrNull(it, config.model, target.modelOverrides)
                ?: throw ProviderUnavailableException(config.providerId, "The selected Gemini model is unavailable.")
        }
        return Binding(config, target, model)
    }

    private suspend fun requestContext(
        settings: KodexAgentSettings,
        prefix: AgentContextPrefixSource?,
        binding: Binding,
    ): RequestContext {
        val system = listOfNotNull(settings.instructions, prefix?.resolve(settings)?.render())
            .filter { it.isNotBlank() }.joinToString("\n\n")
        val generation = buildJsonObject {
            binding.model?.maxOutputTokens?.takeIf { it > 0 }?.let { put("max_output_tokens", it) }
        }
        val limit = binding.model?.compactionThreshold(settings.autoCompactionTokenLimit) ?: settings.autoCompactionTokenLimit
        return RequestContext(system, generation, tools, limit)
    }

    private suspend fun recoveryCheckpoint(
        storage: KodexAgentStorage,
        through: Long,
        epoch: RevertClock,
        request: RequestContext,
    ): CompactionPoint.Summary? {
        val lastAnswer = storage.getLastCommitsIn(
            1L..through, setOf(CommitType.AssistantMessageFinal), 1, epoch,
        ).lastOrNull()?.position
        val persisted = storage.getCommitsIn(
            (lastAnswer?.commitIndex ?: 1L)..through, (CommitType.IndexCommitTypes + CommitType.WorkCommitTypes), epoch,
        ).filter { lastAnswer == null || it.position > lastAnswer }
        val work = persisted.map { it.commit }
        val required = work.filterIsInstance<CompactionRetainedItem>().filter { it.commitType in setOf(CommitType.IndexEventSteer, CommitType.WorkEvent) }
        val retained = storage.buildCompactionRetainedItems(through, epoch, required)
        val essential = required + retained.filter {
            it is IndexEvent.NoSteer.ProgressNote && it.todo != null || it is IndexEvent.NoSteer.PlanUpdate ||
                it is StablePlanUpdate && it.result == StablePlanUpdateResult.Success
        }
        fun fits(checkpoint: CompactionPoint.Summary): Boolean = safeProjection(indexed(listOf(checkpoint)), null)
            ?.let(request::fits) == true
        val actions = persisted.mapNotNull { row ->
            row.commit.geminiRecoveredAction("${row.commitIndex}:${row.partIndex}")
        }
        val warning = "Partial history. The following actions are historical evidence, not requests to run tools. " +
            "Do not re-run recorded actions; verify unknown effects without replaying them."
        val base = CompactionPoint.Summary(
            (listOf(warning) + actions.map { it.fact }).joinToString("\n"), retained,
        )
        val minimum = if (fits(base)) base else base.copy(retainedItems = essential).takeIf(::fits) ?: return null

        // Keep all current action identities even when large result bodies or earlier history do not fit.
        // Shrink optional excerpts as a batch, avoiding repeated full-window projection for each tool.
        val history = readPlaintextCommitsForHandoff(storage, through, epoch)
        val details = buildDeterministicPlaintextSummary(history.filterNot { it in required })
        val excerpts = actions.mapNotNull { it.result }
        fun withDetails(extra: List<String>) = minimum.copy(summary = (listOf(minimum.summary) + extra).joinToString("\n\n"))
        return sequenceOf(
            withDetails(excerpts + details),
            withDetails(excerpts),
            withDetails(excerpts.takeLast(1)),
            minimum,
        ).first(::fits)
    }

    private data class Binding(val config: AgentProviderConfig.Gemini, val target: GeminiExecutionTarget, val model: ModelInfo?)

    private data class RequestContext(
        val system: String,
        val generation: JsonObject,
        val tools: List<JsonObject>,
        val budget: Long?,
    ) {
        fun validateCheckpoint(batch: List<AgentCommit>) {
            val checkpoint = batch.filterIsInstance<CompactionPoint.Summary>().single()
            check(safeProjection(indexed(listOf(checkpoint)), null)?.let(::fits) == true) { GeminiRecoveryBudgetMessage }
        }

        fun fits(input: List<JsonObject>): Boolean = budget?.let { limit ->
            // Size estimate only; the service's explicit context rejection remains authoritative.
            val chars = system.length.toLong() + tools.sumOf { it.toString().length.toLong() } +
                input.sumOf { it.toString().length.toLong() }
            (chars + 2) / 3 <= limit
        } ?: true

        fun scope(storage: KodexAgentStorage, frontier: MainTrackFrontier, settings: KodexAgentSettings, target: GeminiExecutionTarget): String =
            geminiDigest(sequenceOf(
                "https://generativelanguage.googleapis.com/v1beta/interactions",
                storage.agentId?.value?.toString().orEmpty(), settings.threadId, frontier.revertClock.value.toString(),
                settings.windowId, settings.windowNumber.toString(), settings.cwd.environmentId, settings.cwd.path,
                target.providerId, geminiDigest(sequenceOf(target.apiKey)), target.store.toString(),
                (settings.runner as AgentRunnerSettings.Gemini).providerConfig.model.value,
                system, generation.toString(), JsonArray(tools).toString(),
            ))
    }

}

private val GeminiCompactionLogger = KotlinLogging.logger {}

private const val GeminiRecoveryBudgetMessage =
    "Gemini cannot fit the unanswered input and the recorded tool actions. Choose a larger context or reduce the configured prefix/tools."

private data class GeminiRecoveredAction(val fact: String, val result: String?)

private fun AgentCommit.geminiRecoveredAction(position: String): GeminiRecoveredAction? {
    if (this is IndexEvent.NoSteer.PlanUpdate) return null
    if (this is StableAcpToolCall) {
        return GeminiRecoveredAction(
            "$title [$toolCallId]: ACP status=$status; history $position.",
            summary?.takeIf(String::isNotBlank)?.take(700)?.let { "Result [$toolCallId]: $it" },
        )
    }
    if (this !is AgentCommit.CompletedTool) return null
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

private fun geminiTool(tool: ToolSpec): JsonObject? {
    val parameters = when (tool) {
        is ResponsesApiTool -> Json.encodeToJsonElement(ResponsesApiTool.serializer(), tool).jsonObject["parameters"]
            ?: error("Local tool is missing its parameter schema.")
        is FreeformTool -> if (tool.name != ApplyPatchTools.Name) return null else buildJsonObject {
            put("type", "object")
            putJsonObject("properties") { putJsonObject("patch") { put("type", "string") } }
            putJsonArray("required") { add("patch") }
        }
        is ResponsesApiNamespace -> return null
    }
    val (name, description) = when (tool) {
        is ResponsesApiTool -> tool.name to tool.description
        is FreeformTool -> tool.name to tool.description
        is ResponsesApiNamespace -> error("Namespaces are not declared in Gemini.")
    }
    return buildJsonObject {
        put("type", "function")
        put("name", name)
        put("description", description)
        put("parameters", parameters)
    }
}

private fun geminiUser(value: String): JsonObject = buildJsonObject {
    put("type", "user_input")
    putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", value) }) }
}

private fun indexed(commits: List<AgentCommit>): List<IndexedAgentCommit> =
    commits.mapIndexed { ordinal, commit -> IndexedAgentCommit(1L, commit, partIndex = ordinal) }

private fun safeProjection(rows: List<IndexedAgentCommit>, scope: String?, after: HistoryPosition? = null): List<JsonObject>? =
    try {
        projectGeminiHistory(rows, scope, after)
    } catch (_: ReplayProjectionFailure) {
        null
    }

private suspend fun KodexAgentStorage.geminiSettings(frontier: MainTrackFrontier): KodexAgentSettings =
    getLastCommitsIn(1L..frontier.mainTrackIndex, setOf(CommitType.SnapshotLlmSettings), 1, frontier.revertClock)
        .last().commit as KodexAgentSettings

private suspend fun KodexAgentStorage.geminiContentHead(frontier: MainTrackFrontier): Long {
    val head = currentHead()
    if (head.revertClock != frontier.revertClock) throw RevertClockMismatchException(frontier.revertClock, head.revertClock)
    return head.headIndex
}

private suspend fun KodexAgentStorage.geminiWindow(through: Long, epoch: RevertClock): List<IndexedAgentCommit> {
    val rows = modelWindowAt(through, epoch)
    val first = rows.firstOrNull() ?: return emptyList()
    val lowerBound = first.position.takeIf { first.commit is CompactionPoint }
    val native = getCommitsIn((lowerBound?.commitIndex ?: 1L)..through, setOf(CommitType.LogOther), epoch)
        .filter { it.commit is StableGeminiModelSteps && (lowerBound == null || it.position > lowerBound) }
    return (rows + native).sortedBy { it.position }.map { row ->
        if (row.commit is CompactionPoint) row.copy(commit = listOf(row.commit).renderHandoffs(agentId, epoch.value).single())
        else row
    }
}

private suspend fun KodexAgentStorage.geminiCursor(
    through: Long, epoch: RevertClock, scope: String, rows: List<IndexedAgentCommit>,
): Pair<HistoryPosition, Continuation.Gemini>? {
    val row = latestActiveContinuationWithIndex(epoch.value, through) ?: return null
    val cursor = row.cursor as? Continuation.Gemini ?: return null
    if (cursor.scope != scope || cursor.interactionId.isBlank()) return null
    val position = HistoryPosition(row.commitIndex, row.partIndex)
    val covered = rows.filter { it.position <= position }
    if (covered.none { it.commitIndex == row.commitIndex && it.commit is StableGeminiModelSteps } ||
        geminiHistoryDigest(covered.map { it.commit }) != cursor.historyDigest
    ) return null
    return position to cursor
}

private fun geminiHistoryDigest(commits: List<AgentCommit>): String = geminiDigest(commits.asSequence().map {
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
