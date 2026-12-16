package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchReplayFailure
import io.github.stream29.kodex.agentstate.contract.SwitchReplayInput
import io.github.stream29.kodex.agentstate.contract.SwitchReplayRejection
import io.github.stream29.kodex.agentstate.contract.SwitchReplayDecision
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.PlanCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase

private const val ManualSummaryCharBudget = 8_000

/** ACP reuses the exact bound cursor; otherwise a new session reads the original durable timeline. */
public object AcpSwitchCodec : SwitchCodec {
    override suspend fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: ContinuationCursor,
        target: SwitchLlmRequest,
    ): Boolean {
        val sourceConfig = (source.runner as? AgentRunnerSettings.Acp)?.providerConfig ?: return false
        val targetConfig = target.providerConfig as? AgentProviderConfig.Acp ?: return false
        return continuation is ContinuationCursor.Acp &&
            continuation.clientConfigId == sourceConfig.clientConfigId &&
            continuation.clientConfigId == targetConfig.clientConfigId &&
            continuation.cwd == source.cwd && continuation.cwd == target.cwd
    }

    override suspend fun validateReplay(
        replay: SwitchReplayInput,
        target: SwitchLlmRequest,
        targetSettings: KodexAgentSettings,
        nativeCheckpointProviderId: String?,
    ): SwitchReplayDecision =
        if (target.providerConfig is AgentProviderConfig.Acp) {
            // ACP reads Kodex history through the host CLI; it does not replay opaque provider items.
            SwitchReplaySelection(replay.incremental != null)
        } else {
            SwitchReplayRejection(SwitchReplayFailure.IncompatibleHistory, "An ACP target binding is required.")
        }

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
            summary = boundedTranscript(lines, ManualSummaryCharBudget),
            retainedItems = retained,
        )
    }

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
