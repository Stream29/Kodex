package io.github.stream29.kodex.frontend.component.history.view

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingSegment
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.utils.applypatch.Patch
import kotlin.time.Duration

public enum class HistoryTextStyle { Normal, Dim, Bold }

/** Semantic role for headings so renderers style roles without string-sniffing labels. */
public enum class HistoryHeadingRole { Default, User, Assistant, Reasoning }

/** Event category rendered by [HistoryContentRenderer.SubagentEvent]. */
public enum class HistorySubagentEventKind { Created, Completed, Failed, Ask }

public data class PendingAcpDisclosure(public val expanded: Boolean, public val toggle: () -> Unit)
public val LocalPendingAcpDisclosure: androidx.compose.runtime.ProvidableCompositionLocal<PendingAcpDisclosure?> =
    staticCompositionLocalOf { null }

/** Disclosure/measurement only. Text preserves empty output, whitespace and line breaks. */
public interface HistoryToolDetails {
    @Composable public fun Text(value: String, style: HistoryTextStyle)
    /** Recorded execution context, with the host's prior text role as fallback. */
    @Composable public fun RecordedMetadata(value: String, fallback: HistoryTextStyle) {
        Text(value, fallback)
    }
    /** Recorded command output; renderers may distinguish its typography without changing content. */
    @Composable public fun RecordedOutput(value: String, style: HistoryTextStyle) {
        Text(value, style)
    }
    @Composable public fun Section(label: String, content: @Composable () -> Unit)
}

public interface HistoryContentRenderer : HistoryFormRenderer {
    @Composable public fun Heading(value: String, style: HistoryTextStyle)
    @Composable public fun Heading(value: String, style: HistoryTextStyle, role: HistoryHeadingRole) {
        Heading(value, style)
    }
    @Composable public fun Text(value: String, style: HistoryTextStyle)
    /** Assistant message text only; other roles and non-text parts keep their original rendering. */
    @Composable public fun AssistantText(value: String) {
        Text(value, HistoryTextStyle.Normal)
    }
    @Composable public fun Markdown(value: String) { AssistantText(value) }
    /** Heading for a streaming reasoning block. */
    @Composable public fun StreamingReasoningHeading(value: String) {
        Text(value, HistoryTextStyle.Dim)
    }
    /** Heading for a streaming assistant message block. */
    @Composable public fun StreamingMessageHeading(value: String) {
        Text(value, HistoryTextStyle.Bold)
    }
    /** Body for an expanded or streaming reasoning block. */
    @Composable public fun ReasoningDetail(value: String) {
        Markdown(value)
    }
    /** Retry observation entry without synthetic elapsed duration. */
    @Composable public fun RetryObservation(title: String, message: String) {
        Frame {
            Heading(title, HistoryTextStyle.Dim)
            Text(message, HistoryTextStyle.Dim)
        }
    }
    @Composable public fun Alert(title: String, content: @Composable () -> Unit) {
        Heading(title, HistoryTextStyle.Bold)
        content()
    }
    @Composable public fun Alert(title: String, isError: Boolean, content: @Composable () -> Unit) {
        Alert(title, content)
    }
    @Composable public fun SubagentEvent(
        kind: HistorySubagentEventKind,
        agentId: AgentId,
        agentName: String?,
        prompt: String?,
        expansionKey: Any,
        elapsed: Duration?,
        onOpen: (() -> Unit)?,
    ) {
        val identity = agentName?.takeIf(String::isNotBlank)?.let { "$it (#${agentId.value})" } ?: "#${agentId.value}"
        val title = when (kind) {
            HistorySubagentEventKind.Created -> "Subagent $identity created"
            HistorySubagentEventKind.Completed -> "Subagent $identity completed"
            HistorySubagentEventKind.Failed -> "Subagent $identity failed"
            HistorySubagentEventKind.Ask -> "Question from subagent #${agentId.value}"
        }
        val dim = kind == HistorySubagentEventKind.Completed || kind == HistorySubagentEventKind.Failed
        Heading(title, if (dim) HistoryTextStyle.Dim else HistoryTextStyle.Normal)
        if (kind == HistorySubagentEventKind.Created && !prompt.isNullOrBlank()) Markdown(prompt)
    }
    @Composable public fun SubagentMessage(title: String, content: @Composable () -> Unit) {
        Heading(title, HistoryTextStyle.Dim)
        content()
    }
    @Composable public fun subagentNavigation(child: AgentId, rowKey: HistoryRowKey): (() -> Unit)? = null
    /** Reports the observed role of the current transient message to its frontend owner. */
    @Composable public fun AssistantStreamEligibility(isAssistant: Boolean?) {}
    /** A recorded error; fallback preserves the host's existing ordinary detail style. */
    @Composable public fun RecordedError(value: String, fallback: HistoryTextStyle) {
        Text(value, fallback)
    }
    /** Recorded execution context, with the host's prior text role as fallback. */
    @Composable public fun RecordedMetadata(value: String, fallback: HistoryTextStyle) {
        Text(value, fallback)
    }
    /** A recorded JSON projection, without reparsing or changing its content. */
    @Composable public fun RecordedJson(value: String, style: HistoryTextStyle) {
        Text(value, style)
    }
    /** Render an answered History `ask_user` event without changing other read-only form surfaces. */
    @Composable public fun RequestUserInput(event: StableAskUserEvent, elapsed: Duration?) {
        HistoryRequestUserInputContent(event, elapsed, this)
    }
    @Composable public fun Tool(
        summary: String, rawName: String?, status: String, expansionKey: Any,
        detailStyle: HistoryTextStyle, expandedSummary: String?,
        content: @Composable (HistoryToolDetails) -> Unit,
    )
    @Composable public fun TerminalExit(
        summary: String, status: String, expansionKey: Any, content: @Composable () -> Unit,
    )
    @Composable public fun StablePatch(event: StablePatch)
    @Composable public fun PendingPatch(diff: Patch)
}

/** Shared tool/ask_user content dispatch. Shell sessions are borrowed, never started or closed here. */
@Composable
public expect fun HistoryEventContent(
    event: AgentCommit, renderer: HistoryContentRenderer,
    elapsed: Duration? = null,
)

@Composable
public expect fun HistoryEventContent(
    event: PendingRecord, renderer: HistoryContentRenderer,
)

/** Same replay accumulator and scheduling for text, tool-input and unknown streaming tails. */
@Composable
public expect fun HistoryStreamingContent(
    item: HistoryStreamingItem, renderer: HistoryContentRenderer, onContentChange: () -> Unit = {},
)

/** Renders one projected streaming segment while preserving stream-scoped keys and content-change notifications. */
@Composable
public expect fun HistoryStreamingSegmentContent(
    segment: HistoryStreamingSegment,
    item: HistoryStreamingItem,
    renderer: HistoryContentRenderer,
    onContentChange: () -> Unit = {},
)

/**
 * Recorded command metadata/output only; never opens a process or a live Shell owner.
 * Omit chunk/session identifiers. A null exit code stays unspecified, and empty output
 * remains meaningful content.
 */
@Composable
public expect fun HistorySpawnTerminalContent(event: StableSpawnTerminal, renderer: HistoryContentRenderer)

public expect fun SpawnTerminalArguments.expandedCommandContext(): String

/** Omits redundant healthy completion labels (`completed`/`succeeded`); preserves active or failed statuses. */
public expect fun String.historyToolDisplayStatus(): String

/** Same nearest-millisecond rounding as the History turn marker; infinite values stay infinite. */
public expect fun Duration.historyElapsedSuffix(): String
