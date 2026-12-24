package io.github.stream29.kodex.cli.sessioncatalog

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogState
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogViewModel
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor

/**
 * Projects task rows by status and environment using the Tasks initial Idle limit.
 * Defaults to [TasksCatalogState.isEnvironmentExpanded] for each environment group's expansion state.
 *
 * @param selected The selected agent, or null when no row is selected.
 */
public expect fun tasksCatalogRows(
    state: TasksCatalogState,
    selected: AgentId?,
    environments: List<EnvironmentDescriptor> = emptyList(),
    isEnvironmentExpanded: (TaskEnvironmentKey) -> Boolean = state::isEnvironmentExpanded,
): List<SessionGroupRow>

/**
 * Projects rows using the caller's Show less reset value [initialIdleLimit].
 * Show more uses the response's [TasksCatalogState.hiddenIdleCount] and can appear alongside Show less.
 *
 * @param selected The selected agent, or null when no row is selected.
 */
public expect fun taskSessionGroupRows(
    state: TasksCatalogState,
    selected: AgentId?,
    environments: List<EnvironmentDescriptor>,
    initialIdleLimit: Int,
    isEnvironmentExpanded: (TaskEnvironmentKey) -> Boolean,
): List<SessionGroupRow>

/** Flat Tasks groups with the same menu, exact row identity and filter semantics as Sessions. */
@Composable
public expect fun TasksCatalogContent(
    viewModel: TasksCatalogViewModel,
    selected: AgentId?,
    renderer: SessionGroupsRenderer,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((text: String) -> Unit)? = null,
    onCollapse: (() -> Unit)? = null,
)

/** Read-only hints for a folded task-environment header, computed from live member summaries. */
public class FoldedTaskHints internal constructor(
    public val running: Boolean,
    public val error: Boolean,
)

/**
 * Computes the folded task-environment hints in one pass over live member summaries.
 *
 * An expanded header returns both hints false without obtaining the summary reader. Otherwise
 * the reader is obtained once and [SessionGroupRow.TaskEnvironmentHeader.memberIds] are visited
 * in original order, reading each visited member once. The same summary independently
 * contributes `displayRunning == true` to [FoldedTaskHints.running] and `hasError == true` to
 * [FoldedTaskHints.error]; missing or unknown values contribute no true value to either hint.
 * Both hints may be true, and scanning stops as soon as they are. An empty group returns both
 * false. The result contains only this evaluation's two independent hints; it does not cache,
 * subscribe, copy `memberIds`, expose the reader, or store values on the row.
 */
@Composable
public expect fun SessionGroupRow.TaskEnvironmentHeader.foldedHints(): FoldedTaskHints
