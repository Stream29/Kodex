package io.github.stream29.kodex.provider.llm.acp

import io.github.stream29.kodex.provider.llm.FrozenSwitchWindow
import io.github.stream29.kodex.provider.llm.SwitchCodec
import io.github.stream29.kodex.provider.llm.checkpointItem
import io.github.stream29.kodex.provider.llm.collectRetainedItems
import io.github.stream29.kodex.provider.llm.buildCompactionRetainedItems
import io.github.stream29.kodex.provider.llm.commitRetainedView
import io.github.stream29.kodex.provider.llm.requiredInbound
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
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

internal suspend fun KodexAgentStorage.acpSummaryAt(
    head: Long,
    epoch: RevertClock,
    required: List<CompactionRetainedItem> = emptyList(),
): CompactionPoint.Summary = AcpSwitchCodec.summaryCheckpoint(
    activeMessageWindowAt(head, epoch),
    buildCompactionRetainedItems(head, epoch, required),
)

internal suspend fun KodexAgentStorage.commitAcpSummary(
    initial: CompactionPoint.Summary,
    tail: List<AgentCommit>,
    through: Long,
    epoch: RevertClock,
    write: suspend (List<AgentCommit>, Long) -> Long,
): Long = commitRetainedView(
    listOf(initial) + tail, through, epoch,
    // A newer creation can displace a previously retained one back into the transcript.
    rebuild = { head -> listOf(acpSummaryAt(head, epoch, initial.requiredInbound())) + tail },
    write = write,
)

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
        val lines = transcriptItems(window, retained).asSequence().flatMap(::plaintext).filter { it.isNotBlank() }.toList()
        val separator = "\n\n"
        val selected = boundedTranscript(lines, ManualSummaryCharBudget, separator.length)
        return CompactionPoint.Summary(
            summary = selected.joinToString(separator) { (line, length) ->
                if (length == line.length) line else "${line.take(length - 1)}…"
            },
            retainedItems = retained,
        )
    }

    internal fun transcriptItems(
        window: List<AgentCommit>,
        retained: List<CompactionRetainedItem>,
    ): List<AgentCommit> {
        val remaining = retained.groupingBy { it.checkpointItem() }.eachCount().toMutableMap()
        fun retainedElsewhere(item: AgentCommit): Boolean {
            if (item !is CompactionRetainedItem) return false
            val key = item.checkpointItem()
            val count = remaining[key] ?: return false
            if (count == 1) remaining.remove(key) else remaining[key] = count - 1
            return true
        }
        return window.asReversed().asSequence()
            .flatMap { commit ->
                when {
                    retainedElsewhere(commit) -> emptySequence()
                    commit is CompactionPoint -> {
                        val previous = when (commit) {
                            is CompactionPoint.Repaired, is CompactionPoint.Pruned ->
                                commit.collectRetainedItems().filterIsInstance<IndexEvent.NoSteer.SubagentCreated>()
                            else -> commit.retainedItems
                        }
                        val items = previous.asReversed().asSequence()
                            .filterNot(::retainedElsewhere)
                        if (commit is CompactionPoint.Summary) sequenceOf(commit) + items else items
                    }
                    else -> sequenceOf(commit)
                }
            }
            .toList().asReversed()
    }

    internal data class AskPayload(val answers: String, val questions: String)

    internal fun askPayload(event: StableAskUserEvent) = AskPayload(
        OpenAiJsonCodec.encodeToString(RequestUserInputResponse.serializer(), event.response),
        OpenAiJsonCodec.encodeToString(RequestUserInputArgs.serializer(), event.arguments),
    )

    private fun plaintext(commit: AgentCommit): Sequence<String> = when (commit) {
        is CompactionPoint.Summary -> sequenceOf(commit.summary)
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
        is StableAskUserEvent -> {
            val (answers, questions) = askPayload(commit)
            sequenceOf("ask_user #${commit.askId} answered.\nanswers: $answers\nquestions: $questions")
        }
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

    internal fun boundedTranscript(lines: List<String>, budget: Int, separatorLength: Int): List<Pair<String, Int>> {
        val selected = ArrayDeque<Pair<String, Int>>()
        var remaining = budget
        for (line in lines.asReversed()) {
            val available = remaining - if (selected.isEmpty()) 0 else separatorLength
            if (available <= 1) break
            val length = minOf(line.length, available)
            selected.addFirst(line to length)
            remaining = available - length
        }
        return selected
    }
}
