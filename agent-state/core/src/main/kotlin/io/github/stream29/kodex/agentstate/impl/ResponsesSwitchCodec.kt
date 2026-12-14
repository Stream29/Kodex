package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchReplayFailure
import io.github.stream29.kodex.agentstate.contract.SwitchReplayInput
import io.github.stream29.kodex.agentstate.contract.SwitchReplayRejection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableServerToolSearch
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ResponseItem

internal data class ResponsesReplayCursor(
    val cursor: ContinuationCursor.Responses,
    val suffix: List<AgentCommit>,
)

/**
 * Resolves whether a Responses continuation cursor and its post-continuation suffix qualify for
 * incremental replay or turnState reuse under [settings] and [usePreviousResponseId].
 * Shared by [ResponsesLlmProvider] and [ResponsesSwitchCodec].
 */
internal fun resolveResponsesReplayCursor(
    cursor: ContinuationCursor,
    continuationTurnId: String?,
    suffix: List<AgentCommit>,
    settings: KodexAgentSettings,
    usePreviousResponseId: Boolean,
): ResponsesReplayCursor? {
    var responsesCursor = (cursor as? ContinuationCursor.Responses)
        ?.takeIf { it.matchesResponsesBinding(settings.runner.providerConfig, settings.cwd) }
        ?: return null
    if (suffix.any { it.commitType in AgentCommitType.ContinuationInvalidatingTypes || it is StableServerToolSearch }) {
        return null
    }
    if (!usePreviousResponseId) {
        if (responsesCursor.turnState.isNullOrBlank()) return null
        responsesCursor = responsesCursor.copy(previousResponseId = null)
    }
    if (responsesCursor.turnState != null && continuationTurnId != settings.turnId) {
        if (responsesCursor.previousResponseId.isNullOrBlank()) return null
        responsesCursor = responsesCursor.copy(turnState = null)
    }
    if (responsesCursor.previousResponseId.isNullOrBlank() && responsesCursor.turnState.isNullOrBlank()) {
        return null
    }
    return ResponsesReplayCursor(responsesCursor, suffix)
}

/**
 * Projects the exact input items for the next Responses request: incremental suffix (dropping
 * already-seen tool calls) only when [usePreviousResponseId] is true and `previousResponseId` is
 * present; otherwise the full replay prefix plus projected active window.
 */
internal suspend fun projectResponsesRequestInput(
    settings: KodexAgentSettings,
    window: suspend () -> List<AgentCommit>,
    incremental: ResponsesReplayCursor?,
    usePreviousResponseId: Boolean,
    prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    project: (List<AgentCommit>) -> List<ResponseItem.HistoryItem>,
): List<ResponseItem.HistoryItem> = when {
    usePreviousResponseId && !incremental?.cursor?.previousResponseId.isNullOrBlank() ->
        project(incremental.suffix).dropSeenToolCalls()
    else -> prefix(settings) + project(window())
}

/** The response ID already carries the tool calls; only their newly committed results are input. */
internal fun List<ResponseItem.HistoryItem>.dropSeenToolCalls(): List<ResponseItem.HistoryItem> =
    filterNot { it is ResponseItem.ToolCall }

/** Target-side checks for replaying the current window through the normal Responses request. */
internal class ResponsesSwitchCodec(
    private val providerResolver: (suspend (providerId: String) -> ProviderExecutionTarget?)?,
    private val contextBudgetTokens: (AgentProviderConfig.Responses, Long?) -> Long?,
    private val storeResponses: Boolean = false,
    private val estimateRequestInput: suspend (KodexAgentSettings, SwitchReplayInput, ResponsesReplayCursor?) -> Long,
) : SwitchCodec {
    override suspend fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: ContinuationCursor,
        target: SwitchLlmRequest,
    ): Boolean {
        return continuation is ContinuationCursor.Responses &&
            continuation.matchesResponsesBinding(source.runner.providerConfig, source.cwd) &&
            continuation.matchesResponsesBinding(target.providerConfig, target.cwd)
    }

    override suspend fun validateReplay(
        replay: SwitchReplayInput,
        target: SwitchLlmRequest,
        targetSettings: KodexAgentSettings,
        nativeCheckpointProviderId: String?,
    ): SwitchReplayRejection? {
        val config = targetSettings.runner.providerConfig as? AgentProviderConfig.Responses
            ?: return SwitchReplayRejection(
                SwitchReplayFailure.IncompatibleHistory,
                "A Responses replay requires a Responses target.",
            )
        val resolved = providerResolver?.let { it(config.providerId) ?: throw ProviderUnavailableException(config.providerId) }
        val resolvedCursor = replay.incremental?.let { inc ->
            resolveResponsesReplayCursor(
                cursor = inc.continuation,
                continuationTurnId = inc.continuationTurnId,
                suffix = inc.suffix,
                settings = targetSettings,
                usePreviousResponseId = storeResponses,
            )
        }
        val usesIncremental = storeResponses && !resolvedCursor?.cursor?.previousResponseId.isNullOrBlank()
        if (!usesIncremental) {
            val checkpoints = replay.window.filterIsInstance<StableContextCompaction>()
            if (checkpoints.isNotEmpty() && (checkpoints.any { it.encryptedContent.isBlank() } ||
                    !canReadNativeCheckpoint(nativeCheckpointProviderId, config.providerId, resolved?.target))
            ) {
                return SwitchReplayRejection(
                    SwitchReplayFailure.UnreadableNativeCheckpoint,
                    "Provider '${config.providerId}' cannot replay this window's encrypted native checkpoint.",
                )
            }
        }
        val budget = contextBudgetTokens(config, targetSettings.autoCompactionTokenLimit) ?: return null
        val estimated = estimateRequestInput(targetSettings, replay, resolvedCursor)
        if (estimated > budget) {
            return SwitchReplayRejection(
                SwitchReplayFailure.ContextBudgetExceeded,
                "The projected replay input is estimated at $estimated tokens; the target context budget is $budget tokens.",
            )
        }
        return null
    }

    private suspend fun canReadNativeCheckpoint(
        originProviderId: String?,
        targetProviderId: String,
        target: ProviderTarget?,
    ): Boolean {
        if (originProviderId == targetProviderId) return true
        if (originProviderId == null || target == null) return false
        val origin = providerResolver?.invoke(originProviderId)?.target ?: return false
        // A second provider alias may use the same upstream and encryption scope, even
        // though it must not inherit the original binding's continuation cursor.
        return origin.baseUrl.trimEnd('/') == target.baseUrl.trimEnd('/') &&
            if (origin.chatGptAccountId != null) origin.chatGptAccountId == target.chatGptAccountId
            else target.chatGptAccountId == null && origin.bearerToken == target.bearerToken
    }
}

internal fun ContinuationCursor.Responses.matchesResponsesBinding(
    config: AgentProviderConfig,
    cwd: AgentCwd,
): Boolean = config is AgentProviderConfig.Responses &&
    providerId == config.providerId && model == config.model && this.cwd == cwd
