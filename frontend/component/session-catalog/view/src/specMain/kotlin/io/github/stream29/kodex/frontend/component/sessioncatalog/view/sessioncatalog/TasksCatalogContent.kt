package io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogViewModel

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

/** Read-only hints for a folded environment header, computed from live member summaries. */
public class FoldedEnvironmentHints internal constructor(
    public val running: Boolean,
    public val error: Boolean,
)

/**
 * Computes folded environment hints in one pass over live member summaries.
 *
 * When [expanded] is `true`, returns both hints false without obtaining the summary reader.
 * Otherwise the reader is obtained once and [memberIds] are visited in original order, reading
 * each visited member at most once. The same summary independently contributes
 * `displayRunning == true` to [FoldedEnvironmentHints.running] and `hasError == true` to
 * [FoldedEnvironmentHints.error]; missing or unknown values contribute no true value to either
 * hint. Both hints may be true, and scanning stops as soon as they are. An empty sequence
 * returns both false. The result contains only this evaluation's two independent hints; it does
 * not cache, subscribe, copy [memberIds], expose the reader, or store values on any row.
 */
@Composable
public expect fun foldedHints(
    expanded: Boolean,
    memberIds: Sequence<AgentId>,
): FoldedEnvironmentHints
