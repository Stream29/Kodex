package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.State
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionDirectory
import io.github.stream29.kodex.frontend.component.agent.contract.ContextInspectionViewModel

/**
 * Host-level visibility, occlusion, and window-focus environment for Context Inspection (§1).
 *
 * - TUI sets [canShowContent] to `contentRows > 1 && contentColumns > 0` so collapsed or
 *   zero-content layouts never drive `openPanel()` reads.
 * - Web provides [isOccluded] (modals/dialogs/menus) and [isWindowFocused] so occlusion delays
 *   initial open, keeps an already-open panel alive while pausing new reads and blocking
 *   interaction, and clears gestures/hover on occlusion or blur without counting as overview resume.
 */
public data class ContextInspectionHostEnvironment(
    public val canShowContent: Boolean = true,
    public val isOccluded: Boolean = false,
    public val isWindowFocused: Boolean = true,
)

/**
 * Opaque host-owned controller holder mounted above Web's docked and drawer sidebar branches so
 * switching between docked and drawer keeps the exact same open session and controller without
 * closing/reopening or losing viewport/incremental-graph state (§1).
 */
public interface ContextInspectionPanelHost : AutoCloseable {
    public override fun close()
}

/** Remembers a host-scoped [ContextInspectionPanelHost] and releases it synchronously on dispose (§1). */
@Composable
public expect fun rememberContextInspectionPanelHost(): ContextInspectionPanelHost

/** Optional host controller holder provided above Web's docked and drawer sidebar branches (§1). */
public expect val LocalContextInspectionPanelHost: ProvidableCompositionLocal<ContextInspectionPanelHost?>

/** Host mount-capacity, occlusion, and window-focus signals for Context Inspection (§1). */
public expect val LocalContextInspectionHostEnvironment: ProvidableCompositionLocal<ContextInspectionHostEnvironment>

/**
 * Live remappable snapshot fields of an active [ContextInspectionHoverBinding], updated in place
 * when same-graph prefix/source changes remap surviving non-source indices without losing the
 * active hover popup or loaded block (§3, §6.1).
 */
public data class ContextInspectionHoverLiveSnapshot(
    public val directory: ContextInspectionDirectory,
    public val snapshot: ContextAxisViewSnapshot,
    public val prefixRevision: Long,
    public val currentSourcesRevision: Long?,
    public val currentSourcesReadAtLabel: String?,
    public val target: ContextAxisHoverTargetState,
)

/**
 * Opening-scoped binding carried by [ApplicationOverlayHover.ContextAxis].
 *
 * Pins one exact [AgentViewModel], [ContextInspectionViewModel], online-verified [directory],
 * immutable [snapshot], [prefixRevision], optional matched [currentSourcesRevision], and initial
 * [target] so late body reads, mount receipts, or dismissals from an earlier opening (`A -> B -> A`)
 * can never affect a replacement opening. When [liveSnapshot] is provided, same-graph prefix
 * updates remap surviving non-source targets without unmounting the popup or re-reading the block.
 */
public class ContextInspectionHoverBinding(
    public val agent: AgentViewModel,
    public val viewModel: ContextInspectionViewModel,
    public val directory: ContextInspectionDirectory,
    public val snapshot: ContextAxisViewSnapshot,
    public val prefixRevision: Long,
    public val currentSourcesRevision: Long?,
    public val target: ContextAxisHoverTargetState,
    public val currentSourcesReadAtLabel: String? = null,
    public val onPopupMountChanged: (Boolean) -> Unit = {},
    public val onPopupEntered: () -> Unit = {},
    public val onActiveEntryIndexChanged: (Int) -> Unit = {},
    public val liveSnapshot: State<ContextInspectionHoverLiveSnapshot>? = null,
)

/**
 * Shared Context Inspection right-sidebar panel wired directly to [selectedAgent]'s real
 * [AgentViewModel.contextInspection] ViewModel, local client-version templates, incremental axis
 * geometry, gesture zoom/pan, reading-pause synchronization, and [ApplicationOverlayState] hover
 * arbitration.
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
 * single-pass [ContextBlockLineIndex] scanning keyed by [ContextBlockContentIdentity], bounded
 * progressive block and in-range item stepping, and immediate body release on unmount.
 */
@Composable
public expect fun ContextInspectionHoverOverlayContent(
    state: ApplicationOverlayState,
    hover: ApplicationOverlayHover.ContextAxis,
    selectedAgent: AgentViewModel?,
    renderer: ContextInspectionRenderer,
    isSideVisible: (SessionSidebarSide) -> Boolean = { true },
): Unit
