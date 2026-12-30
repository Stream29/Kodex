package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.app.history.contract.HistoryReadFailure

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/**
 * One completed apply-patch interaction.
 *
 * @property patchEvent The event resolved for this row, or null if unavailable. Its presence alone
 * does not mean Review can be opened.
 */
public interface PatchHistoryItemViewModel : WorkGroupChildHistoryItemViewModel {
    public override val index: Long
    public val patchEvent: StablePatch?
    public val state: StateFlow<PatchHistoryItemState>

    /** Requests `Collapsed -> Expanded`; all other states are unchanged. */
    public fun expand()

    /** Requests `Expanded -> Collapsed` and releases the detail; other states are unchanged. */
    public fun collapse()
}

/**
 * Complete state machine for one patch row.
 *
 * Viewport removal and session switching preserve the current state. Only an explicit collapse
 * releases [Expanded.event].
 */
public sealed interface PatchHistoryItemState {
    public data class Collapsed(
        public val header: PatchHistoryItemHeader,
    ) : PatchHistoryItemState

    public data class Expanded(
        public val header: PatchHistoryItemHeader,
        public val event: StablePatch,
    ) : PatchHistoryItemState

    public data class Failed(public val failure: HistoryReadFailure) : PatchHistoryItemState
}

/**
 * Complete one-line header retained in every loaded patch state.
 * @throws IllegalArgumentException if [elapsed] is negative or infinite.
 */
public data class PatchHistoryItemHeader(
    public val target: PatchHistoryItemTarget,
    public val status: PatchHistoryItemStatus,
    public val elapsed: Duration,
) {
    init {
        requireHistoryItemElapsed(elapsed)
    }
}

/** File-count information sufficient for a patch's collapsed title. */
public sealed interface PatchHistoryItemTarget {
    /** @throws IllegalArgumentException if [filename] is blank. */
    public data class SingleFile(
        public val filename: String,
    ) : PatchHistoryItemTarget {
        init {
            require(filename.isNotBlank()) { "A patch filename must not be blank." }
        }
    }

    /** @throws IllegalArgumentException if [count] is negative. */
    public data class FileCount(
        public val count: Int,
    ) : PatchHistoryItemTarget {
        init {
            require(count >= 0) { "A patch file count must not be negative." }
        }
    }
}

/** Stable patch completion status used by the collapsed-row renderer. */
public enum class PatchHistoryItemStatus {
    Completed,
    Failed,
}
