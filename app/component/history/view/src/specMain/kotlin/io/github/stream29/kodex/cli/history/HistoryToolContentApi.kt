package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.PlanCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionRegistry
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.WriteStdinArguments
import io.github.stream29.kodex.utils.applypatch.Patch
import kotlin.time.Duration

public enum class HistoryTextStyle { Normal, Dim, Bold }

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
    @Composable public fun Text(value: String, style: HistoryTextStyle)
    /** Assistant message text only; other roles and non-text parts keep their original rendering. */
    @Composable public fun AssistantText(value: String) {
        Text(value, HistoryTextStyle.Normal)
    }
    @Composable public fun Markdown(value: String) { AssistantText(value) }
    @Composable public fun Alert(title: String, content: @Composable () -> Unit) {
        Heading(title, HistoryTextStyle.Bold)
        content()
    }
    @Composable public fun SubagentCard(
        title: String, completed: Boolean, prompt: String?, onOpen: (() -> Unit)?,
    ) {
        Heading(title, if (completed) HistoryTextStyle.Dim else HistoryTextStyle.Normal)
        prompt?.let { Markdown(it) }
    }
    @Composable public fun SubagentMessage(title: String, content: @Composable () -> Unit) {
        Heading(title, HistoryTextStyle.Dim)
        content()
    }
    @Composable public fun subagentNavigation(child: AgentId, creationIndex: Int?): (() -> Unit)? = null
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
    @Composable public fun Plan(value: HistoryPlanModel)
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
    @Composable public fun SubagentSpawn(
        summary: String, expansionKey: Any, content: @Composable () -> Unit,
    )
    @Composable public fun StablePatch(event: StablePatch)
    @Composable public fun PendingPatch(diff: Patch)
}

/** Shared tool/ask_user content dispatch. Shell sessions are borrowed, never started or closed here. */
@Composable
public expect fun HistoryEventContent(
    event: AgentCommit, renderer: HistoryContentRenderer,
    shellSessions: AgentShellSessionRegistry? = null, elapsed: Duration? = null,
)

@Composable
public expect fun HistoryEventContent(
    event: PendingRecord, renderer: HistoryContentRenderer,
    shellSessions: AgentShellSessionRegistry? = null,
)

/** Same replay accumulator and scheduling for text, tool-input and unknown streaming tails. */
@Composable
public expect fun HistoryStreamingContent(
    item: HistoryStreamingItem, renderer: HistoryContentRenderer, onContentChange: () -> Unit = {},
)

@Composable
public expect fun HistoryPlanContent(event: PlanCommit, renderer: HistoryContentRenderer)
@Composable
public expect fun HistoryPlanContent(event: PendingPlanUpdate, renderer: HistoryContentRenderer)

/**
 * Recorded command metadata/output only; never opens a process or a live Shell owner.
 * Omit chunk/session identifiers. A null exit code stays unspecified, and nonempty
 * stdin (including whitespace) and empty output remain meaningful content.
 */
@Composable
public expect fun HistoryCommandContent(event: StableCommandExecution, renderer: HistoryContentRenderer)

public expect fun ExecCommandArguments.expandedCommandContext(): String
public expect fun WriteStdinArguments.expandedCommandContext(): String

/** Same nearest-millisecond rounding as the History turn marker; infinite values stay infinite. */
public expect fun Duration.historyElapsedSuffix(): String
