package io.github.stream29.kodex.agentstorage.contract

import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/** Durable timeline generation, stored in `agents.revert_clock`. Advances only on revert. */
@Serializable
@JvmInline
public value class RevertClock(public val value: Long) {
    init { require(value >= 0L) }
}

/** Durable turn fencing token advanced monotonically when a new turn begins. */
@Serializable
@JvmInline
public value class TurnClock(public val value: Long) {
    init { require(value >= 0L) }
}
