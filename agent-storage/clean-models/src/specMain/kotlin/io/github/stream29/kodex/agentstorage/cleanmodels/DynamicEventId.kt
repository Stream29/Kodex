package io.github.stream29.kodex.agentstorage.cleanmodels

import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/**
 * Strongly typed positive identifier of a durable wait record (`event_awaits.await_id`),
 * allocated monotonically across one logical Kodex Home.
 */
@JvmInline
@Serializable
public value class AwaitId(public val value: Long) : Comparable<AwaitId> {
    init {
        require(value > 0L) { "AwaitId must be positive: $value" }
    }

    override fun compareTo(other: AwaitId): Int = value.compareTo(other.value)

    override fun toString(): String = value.toString()
}

/**
 * Canonical one-shot identity algebra for all observable asynchronous domain transitions
 * within one logical Kodex Home.
 *
 * [encode] and [parseDynamicEventId] form a strict bijection between valid [DynamicEventId]
 * instances and canonical ASCII event strings.
 */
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

    public data class Completed(
        public val agent: AgentId,
        public val completionEpoch: Long,
    ) : DynamicEventId {
        init {
            require(completionEpoch >= 0L) { "Completed event epoch must be non-negative: $completionEpoch" }
        }
    }

    public data class Stopped(
        public val agent: AgentId,
        public val turn: TurnClock,
    ) : DynamicEventId {
        init {
            require(turn.value > 0L) { "Stopped event turn must be positive: ${turn.value}" }
        }
    }

    public data class Fired(
        public val scheduleId: Long,
        public val fireSeq: Long,
    ) : DynamicEventId {
        init {
            require(scheduleId > 0L) { "Fired event scheduleId must be positive: $scheduleId" }
            require(fireSeq > 0L) { "Fired event fireSeq must be positive: $fireSeq" }
        }
    }

    public data class Timeout(public val awaitId: AwaitId) : DynamicEventId
}

/** Encodes this identity into its unique canonical ASCII wire representation. */
public expect fun DynamicEventId.encode(): String

/**
 * Parses a canonical ASCII dynamic event string strictly according to the EBNF grammar.
 *
 * @throws IllegalArgumentException if [text] is not a canonical dynamic event identity.
 */
public expect fun parseDynamicEventId(text: String): DynamicEventId

/** Parses [text] into a [DynamicEventId], or returns `null` if invalid. */
public expect fun parseDynamicEventIdOrNull(text: String): DynamicEventId?
