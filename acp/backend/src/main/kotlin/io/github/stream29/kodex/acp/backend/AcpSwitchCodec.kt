package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentstate.contract.ProviderContinuation
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.PlanCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase

// ACP does not require clients to advertise a context budget. Bound the handoff payload
// conservatively, leaving room for the target's instructions, tools, and next prompt.
private const val HandoffCharBudget = 12_000
private const val HandoffSummaryCharBudget = 8_000

/** ACP reuses only the exact bound cursor; replays and summaries use durable plaintext, not the source client. */
public object AcpSwitchCodec : SwitchCodec {
    override suspend fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: ProviderContinuation,
        target: SwitchLlmRequest,
    ): Boolean {
        val sourceRunner = source.runner as? AgentRunnerSettings.Acp ?: return false
        val targetConfig = target.providerConfig as? AgentProviderConfig.Acp ?: return false
        return continuation is ProviderContinuation.Acp &&
            continuation.externalSessionId.isNotBlank() &&
            sourceRunner.externalSessionId == continuation.externalSessionId &&
            sourceRunner.providerConfig.clientConfigId == targetConfig.clientConfigId &&
            source.cwd == target.cwd
    }

    override suspend fun canReplayDirectly(window: List<AgentCommit>, target: SwitchLlmRequest): Boolean =
        target.providerConfig is AgentProviderConfig.Acp && window.all(::isPlaintextReplayable) &&
            transcript(window).length <= HandoffCharBudget

    override suspend fun repairForReplay(
        window: List<AgentCommit>,
        target: SwitchLlmRequest,
    ): StableSummaryCompaction? {
        if (target.providerConfig !is AgentProviderConfig.Acp) return null
        val retained = mutableListOf<CompactionRetainedItem>()
        var priorSummary = ""
        for (commit in window) {
            when (commit) {
                is CompactionCheckpoint -> {
                    retained += commit.retainedItems.mapNotNull(::repairRetainedItem)
                    if (commit is StableSummaryCompaction) priorSummary = commit.summary
                }
                is CompactionRetainedItem -> repairRetainedItem(commit)?.let(retained::add)
                // Stable local tools store the call and its result together. Drop the whole pair.
                is AgentCommit.CompletedTool, is StableAcpToolCall -> Unit
                // A checkpoint cannot directly retain an assistant/developer message or a
                // non-retainable event. Do not silently discard its recoverable text.
                else -> if (plaintext(commit).any()) return null
            }
        }
        return StableSummaryCompaction(priorSummary, retained).takeIf {
            transcript(listOf(it)).length <= HandoffCharBudget
        }
    }

    override suspend fun summarize(window: List<AgentCommit>, target: SwitchLlmRequest): StableSummaryCompaction? =
        if (target.providerConfig is AgentProviderConfig.Acp) summaryCheckpoint(window) else null

    internal fun summaryCheckpoint(
        window: List<AgentCommit>,
        retained: List<CompactionRetainedItem> = emptyList(),
    ): StableSummaryCompaction {
        val retainedSet = retained.toSet()
        val lines = window.asSequence()
            .flatMap { commit ->
                when {
                    commit in retainedSet -> emptySequence()
                    commit is CompactionCheckpoint -> {
                        val items = commit.retainedItems.asSequence().filterNot { it in retainedSet }.flatMap(::plaintext)
                        if (commit is StableSummaryCompaction) items + commit.summary else items
                    }
                    else -> plaintext(commit)
                }
            }
            .filter { it.isNotBlank() }
            .toList()
        return StableSummaryCompaction(
            summary = boundedTranscript(lines, HandoffSummaryCharBudget),
            retainedItems = retained,
        )
    }

    internal fun seedParts(window: List<AgentCommit>): List<AcpPromptPart> {
        val lines = window.asSequence().flatMap(::plaintext).filter { it.isNotBlank() }.toList()
        val body = boundedTranscript(lines, HandoffCharBudget)
        if (body.isBlank()) return emptyList()
        return listOf(AcpPromptPart.Text("<context_handoff>\n$body\n</context_handoff>"))
    }

    private fun isPlaintextReplayable(commit: AgentCommit): Boolean =
        when (commit) {
            is StableUserMessage -> commit.content.none { it is ContentItem.InputImage }
            is StableAssistantMessage -> commit.content.none { it is ContentItem.InputImage }
            is StableDeveloperMessage -> commit.content.none { it is ContentItem.InputImage }
            is StableAgentMessage -> commit.content.all { it is AgentMessageInputContent.InputText }
            is StableSummaryCompaction -> commit.retainedItems.all(::isPlaintextReplayable)
            is StableContextCompaction, is AgentCommit.CompletedTool, is StableAcpToolCall -> false
            else -> plaintext(commit).any()
        }

    private fun repairRetainedItem(item: CompactionRetainedItem): CompactionRetainedItem? =
        when (item) {
            is StableUserMessage -> item.copy(content = item.content.filterNot { it is ContentItem.InputImage })
                .takeIf { it.content.isNotEmpty() }
            // Live tool identifiers are not meaningful in the new protocol. The plain plan is.
            is PlanCommit -> StableAcpPlanUpdate(item.arguments)
            is StableSubagentCreatedEvent -> item.copy(prompt = "")
            else -> item
        }

    private fun transcript(window: List<AgentCommit>): String =
        window.asSequence().flatMap(::plaintext).filter { it.isNotBlank() }.joinToString("\n\n")

    private fun plaintext(commit: AgentCommit): Sequence<String> = when (commit) {
        is CompactionCheckpoint -> commit.retainedItems.asSequence().flatMap(::plaintext) +
            (if (commit is StableSummaryCompaction) sequenceOf(commit.summary) else emptySequence())
        is StableUserMessage -> sequenceOf("User: ${commit.content.plaintext()}")
        is StableAssistantMessage -> {
            val role = if (commit.phase == MessagePhase.Commentary) "Assistant commentary" else "Assistant"
            sequenceOf("$role: ${commit.content.plaintext()}")
        }
        is StableDeveloperMessage -> sequenceOf("Developer: ${commit.content.plaintext()}")
        is StableAgentMessage -> sequenceOf(
            "Agent ${commit.author} to ${commit.recipient}: " +
                commit.content.filterIsInstance<AgentMessageInputContent.InputText>().joinToString("\n") { it.text },
        )
        is AgentCommit.Steerable -> formatSteerAsPromptParts(listOf(commit)).asSequence()
            .filterIsInstance<AcpPromptPart.Text>().map { it.text }
        is PlanCommit -> sequenceOf(
            "Plan: " + commit.arguments.plan.joinToString("\n") { "- [${it.status}] ${it.step}" },
        )
        is StableSubagentCreatedEvent -> sequenceOf(commit.notice)
        is StableAcpToolCall -> sequenceOf("Remote tool [${commit.status}]: ${commit.title}")
        else -> emptySequence()
    }

    private fun List<ContentItem>.plaintext(): String =
        mapNotNull {
            when (it) {
                is ContentItem.InputText -> it.text
                is ContentItem.OutputText -> it.text
                is ContentItem.InputImage -> null
            }
        }.joinToString("\n")

    private fun boundedTranscript(lines: List<String>, budget: Int): String {
        val selected = ArrayDeque<String>()
        var remaining = budget
        for (line in lines.asReversed()) {
            val separatorLength = if (selected.isEmpty()) 0 else 2
            val available = remaining - separatorLength
            if (available <= 1) break
            selected.addFirst(if (line.length <= available) line else "${line.take(available - 1)}…")
            remaining -= separatorLength + selected.first().length
        }
        return selected.joinToString("\n\n")
    }
}
