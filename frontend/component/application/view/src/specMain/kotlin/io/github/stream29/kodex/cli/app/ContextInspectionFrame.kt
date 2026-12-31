package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionDirectory
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionViewModel

/**
 * Immutable opening-scoped binding carried by [ApplicationOverlayHover.ContextAxis].
 *
 * Pins one exact [AgentViewModel], [ContextInspectionViewModel], online-verified [directory],
 * immutable [snapshot], [prefixRevision], optional matched [currentSourcesRevision], and initial
 * [target] so late body reads, mount receipts, or dismissals from an earlier opening (`A -> B -> A`)
 * can never affect a replacement opening.
 */
public class ContextInspectionHoverBinding(
    public val agent: AgentViewModel,
    public val viewModel: ContextInspectionViewModel,
    public val directory: ContextInspectionDirectory,
    public val snapshot: ContextAxisViewSnapshot,
    public val prefixRevision: Long,
    public val currentSourcesRevision: Long?,
    public val target: ContextAxisHoverTargetState,
    public val onPopupMountChanged: (Boolean) -> Unit = {},
    public val onPopupEntered: () -> Unit = {},
    public val onActiveEntryIndexChanged: (Int) -> Unit = {},
)

/**
 * Shared Context Inspection right-sidebar panel wired directly to [selectedAgent]'s real
 * [AgentViewModel.contextInspection] ViewModel, local client-version templates, pure axis
 * geometry, gesture zoom/pan, and [ApplicationOverlayState] hover arbitration.
 *
 * Never pre-fetches item bodies, never simulates hover, and never exposes `Through` or manual
 * commit-index jump inputs. When [overlays] is `null`, the panel stays in structure-only mode.
 */
@Composable
public expect fun ContextInspectionSidebarContent(
    side: SessionSidebarSide,
    selectedAgent: AgentViewModel?,
    renderer: ContextInspectionRenderer,
    overlays: ApplicationOverlayState? = null,
): Unit

/**
 * Shared delayed-mount left-anchored hover popup lifecycle for [ApplicationOverlayHover.ContextAxis].
 *
 * Enforces the 300ms real-motion settle delay, exact binding/generation/directory/prefix/anchor/
 * left-space/mount verification prior to any body read, local-only template and identity resolution,
 * bounded progressive block and in-range item stepping, and immediate body release on unmount.
 */
@Composable
public expect fun ContextInspectionHoverOverlayContent(
    state: ApplicationOverlayState,
    hover: ApplicationOverlayHover.ContextAxis,
    selectedAgent: AgentViewModel?,
    renderer: ContextInspectionRenderer,
    isSideVisible: (SessionSidebarSide) -> Boolean = { true },
): Unit
