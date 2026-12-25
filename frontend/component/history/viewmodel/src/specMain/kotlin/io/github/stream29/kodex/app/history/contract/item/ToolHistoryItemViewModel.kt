package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.app.history.contract.HistoryReadFailure

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExpandableToolCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableImageGenerationCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.frontend.component.history.viewmodel.AcpHistoryTitle
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/** One completed ordinary tool call which can reveal its complete stable event on demand. */
public interface ToolHistoryItemViewModel : WorkGroupChildHistoryItemViewModel {
    public override val index: Long
    public val state: StateFlow<ToolHistoryItemState>

    /** Requests `Collapsed -> Expanded`; all other states are unchanged. */
    public fun expand()

    /** Requests `Expanded -> Collapsed` and releases the detail; other states are unchanged. */
    public fun collapse()
}

/**
 * Complete state machine for an ordinary tool row.
 *
 * Viewport removal and session switching preserve the current state. Only an explicit collapse
 * releases [Expanded.event].
 */
public sealed interface ToolHistoryItemState {
    /** The header is ready and no complete tool payload is retained by this item. */
    public data class Collapsed(
        public val header: ToolHistoryItemHeader,
    ) : ToolHistoryItemState

    /**
     * The complete tool event is retained and can be rendered without another storage read.
     * @throws IllegalArgumentException if [event] belongs to a specialized item instead of an
     * ordinary tool (for example Patch or Plan Update).
     */
    public data class Expanded(
        public val header: ToolHistoryItemHeader,
        public val event: ExpandableToolCommit,
    ) : ToolHistoryItemState {
        init {
            require(event.isOrdinaryHistoryToolEvent) {
                "An ordinary tool history item cannot contain a specialized breaker event."
            }
        }
    }

    /** Header decoding failed; the View renders the red error fallback. */
    public data class Failed(public val failure: HistoryReadFailure) : ToolHistoryItemState
}

/** Lightweight one-line presentation retained in every loaded ordinary-tool state. */
public sealed interface ToolHistoryItemHeader {
    public val elapsed: Duration

    /**
     * A tool whose collapsed presentation is independent of external live state.
     * @throws IllegalArgumentException if [summary]/[status] is blank or [elapsed] is negative/infinite.
     */
    public data class Summary(
        public val summary: String,
        public val status: String,
        override val elapsed: Duration,
        public val acpTitle: AcpHistoryTitle? = null,
    ) : ToolHistoryItemHeader {
        init {
            require(summary.isNotBlank()) { "A tool history summary must not be blank." }
            require(status.isNotBlank()) { "A tool history status must not be blank." }
            requireHistoryItemElapsed(elapsed)
        }
    }

    /**
     * A recorded command execution whose title and color are independent of live processes.
     *
     * Only the recorded intent name and small outcome discriminators are retained. Process
     * output remains exclusive to [ToolHistoryItemState.Expanded].
     * @throws IllegalArgumentException if [elapsed] is negative or infinite.
     */
    public data class SpawnTerminal(
        public val intentName: String,
        public val result: SpawnTerminalHistoryResult,
        override val elapsed: Duration,
    ) : ToolHistoryItemHeader {
        init {
            requireHistoryItemElapsed(elapsed)
        }
    }
}

public sealed interface SpawnTerminalHistoryResult {
    public data class Output(
        public val exitCode: Int?,
    ) : SpawnTerminalHistoryResult

    public data object Failure : SpawnTerminalHistoryResult
}

/** Exhaustive classification shared by the loader and its expanded-state invariant. */
public val ExpandableToolCommit.isOrdinaryHistoryToolEvent: Boolean
    get() = when (this) {
        is StablePatch -> false

        is StableAcpToolCall,
        is StableAwait,
        is StableSpawnTerminal,
        is StableFallbackJsonTool,
        is StableImageGenerationCall,
        is StableInvalidToolCall,
        is StableReadMedia,
        is StableServerToolSearch,
        is StableWebSearchCall -> true
    }
