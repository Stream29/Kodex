package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.provider.llm.FrozenSwitchWindow
import io.github.stream29.kodex.provider.llm.SwitchCodec
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse

private const val ManualSummaryCharBudget = 8_000

/** ACP reuses the exact bound cursor; otherwise a new session reads the original durable timeline. */
internal object AcpSwitchCodec : SwitchCodec {
    override suspend fun prepare(
        source: KodexAgentSettings,
        target: KodexAgentSettings,
        frozen: FrozenSwitchWindow,
    ): SwitchCodec = if (frozen.settled.isEmpty()) this else object : SwitchCodec by AcpSwitchCodec {
        override fun canReuseContinuation(
            source: KodexAgentSettings,
            continuation: Continuation,
            target: KodexAgentSettings,
        ) = false
    }

    override fun replacement(
        window: List<AgentCommit>,
        through: HistoryPosition,
        target: KodexAgentSettings,
        retainedItems: List<CompactionRetainedItem>,
    ): CompactionPoint? = null

    override fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: Continuation,
        target: KodexAgentSettings,
    ): Boolean {
        val sourceConfig = (source.runner as? AgentRunnerSettings.Acp)?.providerConfig ?: return false
        val targetConfig = target.runner.providerConfig as? AgentProviderConfig.Acp ?: return false
        return continuation is Continuation.Acp &&
            continuation.clientConfigId == sourceConfig.clientConfigId &&
            continuation.clientConfigId == targetConfig.clientConfigId &&
            continuation.cwd == source.cwd && continuation.cwd == target.cwd
    }

    override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean = false

    internal fun summaryCheckpoint(
        window: List<AgentCommit>,
        retained: List<CompactionRetainedItem> = emptyList(),
    ): CompactionPoint.Summary {
        val remaining = retained.groupingBy { it }.eachCount().toMutableMap()
        fun retainedElsewhere(item: AgentCommit): Boolean {
            if (item !is CompactionRetainedItem) return false
            val count = remaining[item] ?: return false
            if (count == 1) remaining.remove(item) else remaining[item] = count - 1
            return true
        }
        val lines = window.asReversed().asSequence()
            .flatMap { commit ->
                when {
                    retainedElsewhere(commit) -> emptySequence()
                    commit is CompactionPoint -> {
                        val items = commit.retainedItems.asReversed().asSequence()
                            .filterNot(::retainedElsewhere).flatMap(::plaintext)
                        if (commit is CompactionPoint.Summary) sequenceOf(commit.summary) + items else items
                    }
                    else -> plaintext(commit)
                }
            }
            .filter { it.isNotBlank() }
            .toList().asReversed()
        return CompactionPoint.Summary(
            summary = boundedTranscript(lines, ManualSummaryCharBudget),
            retainedItems = retained,
        )
    }

    private fun plaintext(commit: AgentCommit): Sequence<String> = when (commit) {
        is CompactionPoint -> commit.retainedItems.asSequence().flatMap(::plaintext) +
            (if (commit is CompactionPoint.Summary) sequenceOf(commit.summary) else emptySequence())
        is StableUserMessage -> sequenceOf("User: ${commit.content.plaintext()}")
        is AssistantMessage -> {
            val role = if (commit.phase == MessagePhase.Commentary) "Assistant commentary" else "Assistant"
            sequenceOf("$role: ${commit.content.plaintext()}")
        }
        is IndexEvent.NoSteer.LegacyDeveloperMessage -> sequenceOf("Developer: ${commit.content.plaintext()}")
        is StableAgentMessage -> sequenceOf(
            "Agent ${commit.author} to ${commit.recipient}: " +
                commit.content.filterIsInstance<AgentMessageInputContent.InputText>().joinToString("\n") { it.text },
        )
        is StableAskUserEvent -> sequenceOf(
            "ask_user #${commit.askId} answered.\n" +
                "answers: ${OpenAiJsonCodec.encodeToString(RequestUserInputResponse.serializer(), commit.response)}\n" +
                "questions: ${OpenAiJsonCodec.encodeToString(RequestUserInputArgs.serializer(), commit.arguments)}",
        )
        is AgentCommit.Steerable -> formatSteerAsPromptParts(listOf(commit)).asSequence()
            .filterIsInstance<AcpPromptPart.Text>().map { it.text }
        is IndexEvent.NoSteer.SubagentCreated -> sequenceOf(commit.notice)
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
