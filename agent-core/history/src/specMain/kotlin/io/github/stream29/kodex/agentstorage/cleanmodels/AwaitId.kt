package io.github.stream29.kodex.agentstorage.cleanmodels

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
