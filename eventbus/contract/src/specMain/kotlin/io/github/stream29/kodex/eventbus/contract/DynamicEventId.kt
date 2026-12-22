package io.github.stream29.kodex.eventbus.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
/** Canonical one-shot identities within one Home; [encode] and [parseDynamicEventId] are inverses. */
public sealed interface DynamicEventId {
    public data class Exited(public val ref: EnvironmentTerminalRef) : DynamicEventId

    public data class Resolved(
        public val agent: AgentId,
        public val epoch: RevertClock,
        public val ask: AskId,
    ) : DynamicEventId {
        init {
            require(epoch.value >= 0L) { "Resolved event epoch must be non-negative: ${epoch.value}" }
        }
    }

    public data class Completed(public val agent: AgentId) : DynamicEventId

    public data class Stopped(
        public val agent: AgentId,
        public val turn: TurnClock,
    ) : DynamicEventId {
        init {
            require(turn.value > 0L) { "Stopped event turn must be positive: ${turn.value}" }
        }
    }

}

/** Encodes this identity into its unique canonical ASCII wire representation. */
public expect fun DynamicEventId.encode(): String

/** Canonical command and `source_event_id` key for delivering [eventKey] to [recipient]. */
public expect fun dynamicEventDeliveryCommandId(eventKey: String, recipient: AgentId): String

/**
 * Parses a canonical ASCII dynamic event string strictly according to the EBNF grammar.
 *
 * @throws IllegalArgumentException if [text] is not a canonical dynamic event identity.
 */
public expect fun parseDynamicEventId(text: String): DynamicEventId

/** Parses [text] into a [DynamicEventId], or returns `null` if invalid. */
public expect fun parseDynamicEventIdOrNull(text: String): DynamicEventId?
