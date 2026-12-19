package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentcontext.prefix.render.render
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstate.tool.toPendingToolDraft
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.historyReadInstruction
import io.github.stream29.kodex.agentstorage.contract.ext.switchHandoffAt
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.withHandoffProgress
import io.github.stream29.kodex.agentstorage.contract.ext.handoffProgressAt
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
        override suspend fun canReuseContinuation(
            source: KodexAgentSettings,
            continuation: ContinuationCursor,
            target: SwitchLlmRequest,
        ): Boolean = continuation is ContinuationCursor.Gemini &&
            source.runner.providerConfig == target.providerConfig && source.cwd == target.cwd

        override suspend fun validateReplay(
            replay: SwitchReplayInput,
            target: SwitchLlmRequest,
            targetSettings: KodexAgentSettings,
            nativeCheckpointProviderId: String?,
        ): SwitchReplayDecision {
            val source = checkNotNull(replay.source)
            val binding = binding(targetSettings)
            val request = requestContext(targetSettings, prefixSource.takeIf { replay.validateTurnPrefix }, binding)
            val settlement = replay.window.drop(replay.persisted.size)
            val delta = settlement.mapIndexed { ordinal, event ->
                IndexedAgentCommit(source.throughIndex + 1, event, ordinal = ordinal)
            }
            val progress = if (replay.fromAcp) {
                source.storage.handoffProgressAt(source.throughIndex, source.revertClock, nativeOnly = true)
            } else emptyList()
            val marker = StableSwitchHandoff(SwitchMode.Replay, 0, accepted = true, progress = progress)
            fun project(rows: List<IndexedAgentCommit>, handoff: StableSwitchHandoff) = safeProjection(
                rows.withHandoffProgress(handoff.copy(through = HistoryPosition(source.throughIndex + 1, Int.MAX_VALUE))), null,
            )
            fun replaySelection(rows: List<IndexedAgentCommit>) = SwitchReplaySelection(false, handoff = marker,
                validateRetention = { batch ->
                    check(project(rows, batch.filterIsInstance<StableSwitchHandoff>().single())?.let(request::fits) == true) {
                        GeminiRecoveryBudgetMessage
                    }
                },
            )
            val projected = project(replay.persisted + delta, marker)
            val needsReadTool = replay.window.any { it is StableSummaryCompaction && it.handoff?.readHistory == true }
            if (projected != null && (!needsReadTool || canRead(source.storage)) && request.fits(projected)) {
                return replaySelection(replay.persisted + delta)
            }
            // An opaque source checkpoint need not force a lossy switch if readable history still fits.
            val readable = readPlaintextCommitsForHandoff(source.storage, source.throughIndex, source.revertClock)
            val recovered = project(indexed(readable + settlement), marker)
            if (!recovered.isNullOrEmpty() && request.fits(recovered)) {
                // The ordinary target request can recover this view again; do not copy the whole
                // original history into a checkpoint or require the source provider to run.
                return replaySelection(indexed(readable + settlement))
            }
            val choice = recoveryCheckpoint(source, request, preferRead = true, settlement)
                ?: return SwitchReplayRejection(SwitchReplayFailure.ContextBudgetExceeded, GeminiRecoveryBudgetMessage)
            return SwitchReplaySelection(
                continuationReused = false,
                checkpoint = choice,
                validateRetention = { request.validateCheckpoint(source.storage, source.revertClock, it) },
                handoff = StableSwitchHandoff(
                    if (choice.handoff?.readHistory == true) SwitchMode.ReadHistory else SwitchMode.Compact,
                    0, accepted = true,
                ),
            )
        }
    }

    override suspend fun requestLlm(host: ProviderHost, turn: ProviderTurn, prefix: AgentContextPrefixSource): RequestFinish {
        if (host.hasValidPreemptingControl()) return RequestFinish.Deferred
        var attempted = false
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
            val requiresRead = rows.any { (it.commit as? StableSummaryCompaction)?.handoff?.readHistory == true }
            val priorRecovery = storage.switchHandoffAt(historyThrough, frontier.revertClock)
                ?.takeIf { it.reason == "gemini_context_recovery" && it.through != null }
            val recoveredSinceInput = priorRecovery?.through?.let { boundary ->
                rows.none { it.position > boundary && it.commit.commitType in AgentCommitType.InboundSteerTypes }
            } == true
            val exhausted = recoveredSinceInput && priorRecovery.mode == SwitchMode.Compact
            val direct = if (requiresRead && !canRead(storage)) null else safeProjection(rows, scope)
            val underlying = if (direct == null) {
                val readable = readPlaintextCommitsForHandoff(storage, historyThrough, frontier.revertClock)
                val marker = rows.firstOrNull { it.commit is StableSwitchHandoff }
                val fallback = indexed(readable)
                safeProjection(if (marker == null) fallback else fallback.withHandoffProgress(marker.commit as StableSwitchHandoff), null)
            } else null
            val full = direct ?: underlying
            val source = SwitchReplaySource(storage, historyThrough, frontier.revertClock) {
                val current = host.currentFrontier()
                if (current != frontier) throw MainTrackFrontierMismatchException(frontier.turnClock, frontier.mainTrackIndex, current)
            }
            if (full == null || !context.fits(full)) {
                if (exhausted) {
                    error("Gemini cannot fit the remaining input and required configuration in its context window.")
                }
                val checkpoint = checkNotNull(recoveryCheckpoint(source, context, preferRead = !requiresRead && !recoveredSinceInput)) {
                    GeminiRecoveryBudgetMessage
                }
                host.installGeminiWindow(frontier, settings, replayThrough, checkpoint) { context.validateCheckpoint(storage, frontier.revertClock, it) }
                continue
            }
            if (full.isEmpty()) return if (attempted) RequestFinish.Finish else RequestFinish.Skipped
            val candidate = if (binding.target.store && direct != null)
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
            source.requireCurrent()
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
                                frontier, listOf(StableContinuationInvalid("gemini_id_rejected")), replayThrough = replayThrough,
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
                if (failure.kind != GeminiInteractionsErrorKind.CONTEXT_WINDOW_EXCEEDED ||
                    exhausted
                ) throw failure
                val checkpoint = checkNotNull(recoveryCheckpoint(source, context, preferRead = !requiresRead && !recoveredSinceInput)) {
                    GeminiRecoveryBudgetMessage
                }
                host.installGeminiWindow(frontier, settings, replayThrough, checkpoint) { context.validateCheckpoint(storage, frontier.revertClock, it) }
                continue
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
            val cursor = response.id?.takeIf { binding.target.store && direct != null }?.let {
                StableContinuation(
                    ContinuationCursor.Gemini(it, scope, geminiHistoryDigest(rows.map { row -> row.commit } + projected.commits)),
                    frontier.revertClock.value,
                )
            } ?: StableContinuationInvalid("gemini_local_replay")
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
                        (replayThrough + 1)..Int.MAX_VALUE, setOf(AgentCommitType.LlmRequestMetaResponse), frontier.revertClock,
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
                if (actual != frontier.copy(mainTrackIndex = observed.index)) {
                    throw MainTrackFrontierMismatchException(frontier.turnClock, observed.index, actual)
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
    ): Int {
        host.requireActiveTurn()
        val frontier = host.currentFrontier()
        val settings = host.storage.geminiSettings(frontier)
        val through = host.storage.geminiContentHead(frontier)
        val context = requestContext(settings, prefix, binding(settings))
        val checkpoint = checkNotNull(recoveryCheckpoint(
            SwitchReplaySource(host.storage, through, frontier.revertClock) { host.requireActiveTurn() },
            context, preferRead = false,
        )) { GeminiRecoveryBudgetMessage }
        return host.storage.commitRetainedView(listOfNotNull(
            checkpoint, settings.nextContextWindow(), LlmRequestMeta.Compaction(0), StableContinuationInvalid("gemini_compaction"),
            StableResume(reason = null, commandId = null).takeIf { trigger == CompactionTrigger.Auto },
        ), through, frontier.revertClock, { context.validateCheckpoint(host.storage, frontier.revertClock, it) }) { batch, head ->
            host.commit(frontier, batch, replayThrough = head)
        }
    }

    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
        localTools.completeToolCall(host, completed)

    override suspend fun clearPending(
        host: ProviderHost,
        message: String,
        includeAwaits: Boolean,
        onCommitted: (Int) -> Unit,
    ): Int = localTools.clearPending(host, message, includeAwaits, onCommitted)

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
        val system = buildList {
            if (settings.instructions.isNotBlank()) add(settings.instructions)
            for (item in prefix?.resolve(settings)?.render().orEmpty()) {
                check(item is ResponseItem.Message && (item.role == MessageRole.Developer || item.role == MessageRole.User))
                for (part in item.content) add((part as ContentItem.InputText).text)
            }
        }.joinToString("\n\n")
        val generation = buildJsonObject {
            binding.model?.maxOutputTokens?.takeIf { it > 0 }?.let { put("max_output_tokens", it) }
        }
        val limit = binding.model?.compactionThreshold(settings.autoCompactionTokenLimit) ?: settings.autoCompactionTokenLimit
        return RequestContext(system, generation, tools, limit)
    }

    private fun canRead(storage: KodexAgentStorage): Boolean = storage.agentId != null && "spawn_terminal" in toolNames

    private suspend fun recoveryCheckpoint(
        source: SwitchReplaySource,
        request: RequestContext,
        preferRead: Boolean,
        settlement: List<AgentCommit> = emptyList(),
    ): StableSummaryCompaction? {
        val storage = source.storage
        val lastAnswer = storage.getLastCommitsIn(
            0..source.throughIndex, setOf(AgentCommitType.AssistantMessageFinal), 1, source.revertClock,
        ).lastOrNull()?.position
        val persisted = storage.getCommitsIn(
            (lastAnswer?.index ?: 0)..source.throughIndex, AgentCommitType.CleanEventTypes, source.revertClock,
        ).filter { lastAnswer == null || it.position > lastAnswer }
        val work = persisted.map { it.commit } + settlement
        val required = work.filterIsInstance<CompactionRetainedItem>().filter { it.commitType in AgentCommitType.InboundSteerTypes }
        val retained = storage.buildCompactionRetainedItems(source.throughIndex, source.revertClock, required)
        val essential = required + retained.filter {
            it is StableMessageCommit && it.todo != null || it is StableAcpPlanUpdate ||
                it is StablePlanUpdate && it.result == StablePlanUpdateResult.Success
        }
        val through = HistoryPosition(source.throughIndex, Int.MAX_VALUE)
        val read = if (preferRead && canRead(storage)) StableSummaryCompaction(
            storage.historyReadInstruction(through, source.revertClock),
            retained, SwitchBoundary(through, readHistory = true),
        ) else null
        fun fits(checkpoint: StableSummaryCompaction): Boolean = safeProjection(indexed(listOf(checkpoint)), null)
            ?.let(request::fits) == true
        if (read != null) {
            for (prefix in listOf(retained, essential, required)) {
                val candidate = read.copy(retainedItems = prefix)
                if (fits(candidate)) return candidate.copy(summary = "Read prior work with kodex agent sql --query.")
            }
        }
        val actions = persisted.mapNotNull { row ->
            row.commit.geminiRecoveredAction("${row.index}:${row.ordinal}")
        } + settlement.mapNotNull { it.geminiRecoveredAction("switch settlement") }
        val warning = "Partial history. The following actions are historical evidence, not requests to run tools. " +
            "Do not re-run recorded actions; verify unknown effects without replaying them."
        val base = StableSummaryCompaction(
            (listOf(warning) + actions.map { it.fact }).joinToString("\n"), retained, SwitchBoundary(through),
        )
        val minimum = if (fits(base)) base else base.copy(retainedItems = essential).takeIf(::fits) ?: return null

        // Keep all current action identities even when large result bodies or earlier history do not fit.
        // Shrink optional excerpts as a batch, avoiding repeated full-window projection for each tool.
        val history = readPlaintextCommitsForHandoff(storage, source.throughIndex, source.revertClock)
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
        fun validateCheckpoint(storage: KodexAgentStorage, epoch: RevertClock, batch: List<AgentCommit>) {
            val checkpoint = batch.filterIsInstance<StableSummaryCompaction>().single()
            val boundary = checkpoint.handoff
            val view = if (boundary?.readHistory == true) checkpoint.copy(
                summary = storage.historyReadInstruction(checkNotNull(boundary.through), epoch),
            ) else checkpoint
            check(safeProjection(indexed(listOf(view)), null)?.let(::fits) == true) { GeminiRecoveryBudgetMessage }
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

private const val GeminiRecoveryBudgetMessage =
    "Gemini cannot fit the unanswered input and the recorded tool actions. Choose a larger context or reduce the configured prefix/tools."

private data class GeminiRecoveredAction(val fact: String, val result: String?)

private fun AgentCommit.geminiRecoveredAction(position: String): GeminiRecoveredAction? {
    if (this is PlanCommit) return null
    if (this is StableAcpToolCall) {
        return GeminiRecoveredAction(
            "$title [$toolCallId]: ACP status=$status; history $position.",
            summary?.takeIf(String::isNotBlank)?.take(700)?.let { "Result [$toolCallId]: $it" },
        )
    }
    if (this !is AgentCommit.CompletedTool && this !is StableFallbackJsonTool) return null
    val items = toResponseHistoryItems()
    val invocation = items.filterIsInstance<ResponseItem.ToolCall>().firstOrNull()
    val name = when (invocation) {
        is ResponseItem.FunctionCall -> invocation.name
        is ResponseItem.CustomToolCall -> invocation.name
        else -> commitType.wireName
    }
    val id = invocation?.callId?.takeIf(String::isNotBlank)
        ?: (this as? AgentCommit.CompletedTool)?.callId?.takeIf(String::isNotBlank)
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
    commits.mapIndexed { ordinal, commit -> IndexedAgentCommit(0, commit, ordinal = ordinal) }

private fun safeProjection(rows: List<IndexedAgentCommit>, scope: String?, after: HistoryPosition? = null): List<JsonObject>? =
    try {
        projectGeminiHistory(rows, scope, after)
    } catch (_: ReplayProjectionFailure) {
        null
    }

private suspend fun KodexAgentStorage.geminiSettings(frontier: MainTrackFrontier): KodexAgentSettings =
    getLastCommitsIn(0..frontier.mainTrackIndex, AgentCommitType.SettingsTypes, 1, frontier.revertClock)
        .last().commit as KodexAgentSettings

private suspend fun KodexAgentStorage.geminiContentHead(frontier: MainTrackFrontier): Int {
    val head = currentHead()
    if (head.revertClock != frontier.revertClock) throw RevertClockMismatchException(frontier.revertClock, head.revertClock)
    return head.headIndex
}

private suspend fun KodexAgentStorage.geminiWindow(through: Int, epoch: RevertClock): List<IndexedAgentCommit> {
    val rows = modelWindowAt(through, epoch)
    val first = rows.firstOrNull() ?: return emptyList()
    val lowerBound = (first.commit as? CompactionCheckpoint)?.let { it.handoff?.through ?: first.position }
    val private = getCommitsIn((lowerBound?.index ?: 0)..through, setOf(AgentCommitType.GeminiModelSteps), epoch)
        .filter { lowerBound == null || it.position > lowerBound }
    // A clipped result no longer represents a signed tool pair. Reproject those rounds as readable facts.
    if (rows.any { (it.commit as? StableSwitchHandoff)?.mode == SwitchMode.Clip }) return rows
    val all = rows + private
    return if (first.commit is CompactionCheckpoint) listOf(first) + (all - first).sortedBy { it.position }
    else all.sortedBy { it.position }
}

private suspend fun KodexAgentStorage.geminiCursor(
    through: Int, epoch: RevertClock, scope: String, rows: List<IndexedAgentCommit>,
): Pair<HistoryPosition, ContinuationCursor.Gemini>? {
    val row = getLastCommitsIn(0..through, AgentCommitType.ContinuationTypes, 1, epoch).lastOrNull() ?: return null
    val record = row.commit as? StableContinuation ?: return null
    val cursor = record.cursor as? ContinuationCursor.Gemini ?: return null
    if (record.revertClock != epoch.value || cursor.scope != scope || cursor.interactionId.isBlank()) return null
    val covered = rows.filter { it.position <= row.position }
    if (covered.none { it.index == row.index && it.commit is StableGeminiModelSteps } ||
        geminiHistoryDigest(covered.map { it.commit }) != cursor.historyDigest
    ) return null
    if (rows.any { it.position > row.position && (it.commit.invalidatesContinuation || it.commit is CompactionCheckpoint) }) return null
    return row.position to cursor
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

private suspend fun ProviderHost.installGeminiWindow(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
    replayThrough: Int,
    checkpoint: StableSummaryCompaction,
    validate: suspend (List<AgentCommit>) -> Unit,
): Int {
    val next = settings.nextContextWindow()
    val mode = if (checkpoint.handoff?.readHistory == true) SwitchMode.ReadHistory else SwitchMode.Compact
    return storage.commitRetainedView(listOf(
        checkpoint, next, LlmRequestMeta.Compaction(0), StableContinuationInvalid("gemini_context_recovery"),
        StableSwitchHandoff(mode, 0, through = checkpoint.handoff?.through, accepted = true, reason = "gemini_context_recovery"),
        StableResume(reason = null, commandId = null),
    ), replayThrough, frontier.revertClock, validate) { batch, head -> commit(frontier, batch, replayThrough = head) }
}
