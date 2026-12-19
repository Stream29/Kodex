package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.app.history.contract.item.HistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import kotlin.time.Duration

public enum class HistoryDisclosureState { Collapsed, Loading, Expanded }

/** Item geometry, focus, context-menu anchors and expansion mounting; never a second row state machine. */
public interface HistoryItemRenderer : HistoryContentRenderer {
    @Composable public fun Error(value: String)
    @Composable public fun Error(value: String, onRetry: (() -> Unit)?) { Error(value) }
    @Composable public fun ItemHeading(value: String, elapsed: Duration, style: HistoryTextStyle)
    @Composable public fun ItemHeading(
        value: String, elapsed: Duration, style: HistoryTextStyle, role: HistoryHeadingRole,
    ) {
        ItemHeading(value, elapsed, style)
    }
    @Composable public fun TurnMarker(duration: Duration)
    @Composable public fun Entry(item: HistoryItemViewModel, storageIndex: Long, content: @Composable () -> Unit)
    @Composable public fun GroupHeading(
        group: WorkGroupHistoryItemViewModel, value: String, elapsed: Duration,
        disclosure: HistoryDisclosureState, onClick: () -> Unit,
    )
    /** Called once per nesting level to mount a group's children. */
    @Composable public fun NestedItems(content: @Composable () -> Unit) { content() }

    @Composable public fun Collapsed(
        summary: String, status: String, elapsed: Duration, onClick: () -> Unit,
    )
    /** Disclosure for a reasoning row with a readable summary. */
    @Composable public fun ReasoningHeading(title: String, elapsed: Duration, expanded: Boolean, onClick: () -> Unit) {
        Collapsed(if (expanded) "$title (collapse)" else title, "", elapsed, onClick)
    }
    /** Disclosure for a reasoning row providing both the default title and the untruncated summary. */
    @Composable public fun ReasoningHeading(
        title: String,
        summary: String,
        elapsed: Duration,
        expanded: Boolean,
        onClick: () -> Unit,
    ) {
        ReasoningHeading(title, elapsed, expanded, onClick)
    }
    /** Disclosure for a compaction checkpoint with a readable summary. */
    @Composable public fun CompactionHeading(title: String, elapsed: Duration, expanded: Boolean, onClick: () -> Unit) {
        ReasoningHeading(title, elapsed, expanded, onClick)
    }
    /** A non-null collapse callback mounts the event with externally controlled expanded=true. */
    @Composable public fun Event(
        event: AgentCommit, elapsed: Duration, onCollapse: (() -> Unit)?,
    )
}

/** Reads the exact committed child, including WorkGroup children; no cache, I/O or owner disposal. */
@Composable
public expect fun HistoryItemContent(
    item: HistoryItemViewModel, renderer: HistoryItemRenderer,
)
