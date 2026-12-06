package io.github.stream29.kodex.app.acp

import io.github.stream29.kodex.acp.contract.AcpActiveToolCall
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/** An immutable newest-first snapshot. [get] sends a prefetch hint; [peek] never does. */
public interface AcpHistoryWindow {
    public val size: Int
    public val hasOlder: Boolean
    public val hasNewer: Boolean
    public fun peek(index: Int): AcpHistoryItem?
    public operator fun get(index: Int): AcpHistoryItem?
}

public sealed interface AcpHistoryLoadState {
    public data object Initializing : AcpHistoryLoadState
    public data object Ready : AcpHistoryLoadState
    public data object LoadingOlder : AcpHistoryLoadState
    public data object LoadingNewer : AcpHistoryLoadState
    public data class Failed(public val message: String) : AcpHistoryLoadState
}

public sealed interface AcpHistoryScrollTarget {
    public data object Latest : AcpHistoryScrollTarget
    public data class Item(public val item: AcpHistoryItem) : AcpHistoryScrollTarget
}

/** An identity-based effect; acknowledge the exact instance after scrolling. */
public class AcpHistoryScrollEffect(public val target: AcpHistoryScrollTarget)

/**
 * Tab-owned newest-first history. The initial 192 rows and adjacent 64-row pages count top-level
 * items; expanded work does not consume the 256-row budget. Whole-page eviction protects the
 * viewport plus 64 rows on each side, so the window may temporarily exceed its budget.
 * The renderer reports actual scroll intent, not focus or layout changes.
 */
public interface AcpHistoryViewModel {
    public val window: StateFlow<AcpHistoryWindow>
    public val loadState: StateFlow<AcpHistoryLoadState>
    public val followsLatest: StateFlow<Boolean>
    public val pendingScrollEffect: StateFlow<AcpHistoryScrollEffect?>
    public val activeToolCalls: StateFlow<List<AcpActiveToolCall>>
    public val liveThoughtText: StateFlow<String>
    public val liveMessageText: StateFlow<String>
    public val activeTurnDuration: StateFlow<Duration?>

    /** Accepts the top-level identities from this exact window. Empty clears retention. */
    public fun reportViewport(window: AcpHistoryWindow, visibleItems: List<AcpHistoryItem>)
    public fun setFollowsLatest(window: AcpHistoryWindow, followsLatest: Boolean)
    public fun acknowledgeScrollEffect(effect: AcpHistoryScrollEffect)
    public fun requestScrollToLatest()
    public fun requestScrollToCommitIndex(commitIndex: Int)
}
