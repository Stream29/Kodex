package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.ResponseItem

public actual fun AgentCommit.toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
    when (this) {
        is StableUserMessage -> toResponseHistoryItems()
        is StableAskUserEvent -> toResponseHistoryItems()
        is StableScheduleEvent -> toResponseHistoryItems()
        is StableTerminalExitedEvent -> toResponseHistoryItems()
        is StableSubagentCreatedEvent -> toResponseHistoryItems()
        is StableSubagentCompletedEvent -> toResponseHistoryItems()
        is StableSubagentAskEvent -> toResponseHistoryItems()
        is StableAssistantMessage -> toResponseHistoryItems()
        is StableDeveloperMessage -> toResponseHistoryItems()
        is StableAgentMessage -> toResponseHistoryItems()
        is StablePlanUpdate -> toResponseHistoryItems()
        is StableAcpPlanUpdate -> toResponseHistoryItems()
        is StableContextCompaction -> toResponseHistoryItems()
        is StableSummaryCompaction -> toResponseHistoryItems()
        is StableTurnAborted -> toResponseHistoryItems()
        is StableReasoning -> toResponseHistoryItems()
        is StableSpawnTerminal -> toResponseHistoryItems()
        is StableAwait -> toResponseHistoryItems()
        is StablePatch -> toResponseHistoryItems()
        is StableReadMedia -> toResponseHistoryItems()
        is StableFallbackJsonTool -> toResponseHistoryItems()
        is StableAcpToolCall -> toResponseHistoryItems()
        is StableInvalidToolCall -> toResponseHistoryItems()
        is StableServerToolSearch -> toResponseHistoryItems()
        is StableWebSearchCall -> toResponseHistoryItems()
        is StableImageGenerationCall -> toResponseHistoryItems()
        is StableError, is StableAgentCompleted, is StableAgentReopened, is StableGeminiModelSteps -> emptyList()
        is KodexAgentSettings, is LlmRequestMeta, is UnstableSnapshot, is AskUserSnapshot,
        is ContinuationCommit, is StableRetry, is StableMessageCommit, is StableSwitchHandoff, is StableResponsesObservation,
        ->
            throw IllegalArgumentException("Commit ${commitType.wireName} is not a conversation record.")
    }
