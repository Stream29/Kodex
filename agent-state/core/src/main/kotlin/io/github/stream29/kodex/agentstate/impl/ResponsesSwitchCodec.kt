package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.ProviderContinuation
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.providerContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toResponseHistoryItems
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import kotlinx.coroutines.CancellationException

private const val DefaultReplayBudgetTokens = 128_000L

/** Target-side compatibility policy for migration into a Responses runner. */
public class ResponsesSwitchCodec(
    private val client: OpenAiClient,
    private val providerResolver: (suspend (providerId: String) -> ProviderExecutionTarget?)?,
    private val registeredEnvironmentNames: () -> Map<String, String> = { emptyMap() },
    private val contextBudgetTokens: suspend (SwitchLlmRequest) -> Long? = { null },
) : SwitchCodec {
    override suspend fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: ProviderContinuation,
        target: SwitchLlmRequest,
    ): Boolean {
        val sourceResponses = source.runner as? AgentRunnerSettings.Responses ?: return false
        val targetConfig = target.providerConfig as? AgentProviderConfig.Responses ?: return false
        return continuation is ProviderContinuation.Responses &&
            source.cwd == target.cwd &&
            sourceResponses.providerConfig.providerId == targetConfig.providerId &&
            sourceResponses.providerConfig == targetConfig &&
            sourceResponses.providerContinuation == continuation
    }

    override suspend fun canReplayDirectly(window: List<AgentCommit>, target: SwitchLlmRequest): Boolean {
        if (target.providerConfig !is AgentProviderConfig.Responses) return false
        val projection = projectPlaintextHistoryForCompaction(window, registeredEnvironmentNames())
        if (projection.size < window.sumOf { it.toResponseHistoryItems().size }) return false
        return estimateTokens(projection) <= replayBudget(target)
    }

    override suspend fun repairForReplay(
        window: List<AgentCommit>,
        target: SwitchLlmRequest,
    ): StableSummaryCompaction? {
        if (target.providerConfig !is AgentProviderConfig.Responses) return null
        // The normal history projection is the canonical compatibility filter: opaque ACP and
        // encrypted source-only records are not forwarded as raw protocol payloads.
        val compatible = window.filter { commit ->
            commit !is io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction &&
                (commit is StableSummaryCompaction || commit.toResponseHistoryItems().isNotEmpty())
        }
        val retained = compatible.flatMap { it.toResponseHistoryItems() }
        if (estimateTokens(retained) > replayBudget(target)) return null
        return StableSummaryCompaction(
            summary = "",
            retainedItems = compatible.filterIsInstance<io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem>(),
        )
    }

    override suspend fun summarize(
        window: List<AgentCommit>,
        target: SwitchLlmRequest,
    ): StableSummaryCompaction? {
        val config = target.providerConfig as? AgentProviderConfig.Responses ?: return null
        return try {
            val commits = window.filterNot {
                it is io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
            }
            val history = projectPlaintextHistoryForCompaction(commits, registeredEnvironmentNames())
            val resolved = providerResolver?.let { it(config.providerId) ?: return null }
            val summary = requestLocalCompactionSummary(
                client = client,
                target = resolved?.target,
                model = config.model,
                historyInput = history,
            )
            StableSummaryCompaction(summary = summary)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun replayBudget(target: SwitchLlmRequest): Long =
        contextBudgetTokens(target) ?: DefaultReplayBudgetTokens

    private fun estimateTokens(items: List<ResponseItem.HistoryItem>): Long =
        items.sumOf { item ->
            when (item) {
                is ResponseItem.Message -> item.content.sumOf { content ->
                    when (content) {
                        is ContentItem.InputText -> content.text.length
                        is ContentItem.OutputText -> content.text.length
                        else -> 64
                    }
                }.toLong() / 4L + 1L
                else -> item.toString().length.toLong() / 4L + 1L
            }
        }
}
