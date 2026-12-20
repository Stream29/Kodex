package io.github.stream29.kodex.app.history.contract.item

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import kotlin.time.Duration
import kotlin.time.Instant

/** Closed set of stored commits rendered as conversation message rows. */
public sealed interface HistoryMessageEvent {
    public val commit: IndexCommit

    public data class User(override val commit: StableUserMessage) : HistoryMessageEvent
    public data class Assistant(override val commit: AssistantMessage) : HistoryMessageEvent
    public data class Developer(override val commit: IndexEvent.NoSteer.LegacyDeveloperMessage) : HistoryMessageEvent
    public data class Agent(override val commit: StableAgentMessage) : HistoryMessageEvent
    public data class Schedule(override val commit: StableScheduleEvent) : HistoryMessageEvent
    public data class SubagentCreated(override val commit: IndexEvent.NoSteer.SubagentCreated) : HistoryMessageEvent
    public data class SubagentCompleted(override val commit: StableSubagentCompletedEvent) : HistoryMessageEvent
    public data class SubagentAsk(override val commit: StableSubagentAskEvent) : HistoryMessageEvent

    public companion object {
        public fun fromOrNull(commit: IndexCommit): HistoryMessageEvent? = when (commit) {
            is StableUserMessage -> User(commit)
            is AssistantMessage -> Assistant(commit)
            is IndexEvent.NoSteer.LegacyDeveloperMessage -> Developer(commit)
            is StableAgentMessage -> Agent(commit)
            is StableScheduleEvent -> Schedule(commit)
            is IndexEvent.NoSteer.SubagentCreated -> SubagentCreated(commit)
            is StableSubagentCompletedEvent -> SubagentCompleted(commit)
            is StableSubagentAskEvent -> SubagentAsk(commit)
            else -> null
        }
    }
}

/** A stored user, assistant, developer, or inter-Agent message. */
public interface MessageHistoryItemViewModel : HistoryItemViewModel {
    public val index: Long
    /** Stable committed row identity within the owning history generation. */
    public val rowKey: HistoryRowKey get() = HistoryRowKey(index, 0)
    public val message: HistoryMessageEvent
    public val elapsed: Duration
    /** Complete turn duration rendered below a final assistant message. */
    public val turnDuration: Duration? get() = null
    /** Returns null when there is no matching creation; read failures propagate to the row. */
    public suspend fun readSubagentCreation(): IndexedAgentCommit? = null

    /**
     * Reads this message's exact timestamp without changing its content state.
     * @return null when no timestamp exists at this message's index.
     * @throws IllegalStateException if this item's generation is no longer current before or
     * after reading (including owner close). No timestamp from the replacement is returned.
     * @throws kotlinx.coroutines.CancellationException if the caller or item owner is cancelled.
     * @throws Exception if the captured storage timestamp read fails; failure is not absence.
     */
    public suspend fun readTimestamp(): Instant?
}
