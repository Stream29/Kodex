package io.github.stream29.kodex.agentstorage.cleanmodels

import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/**
 * Strongly typed non-negative identifier of an Agent.
 *
 * A root Agent (one with no parent) also serves as the Session identity.
 * Encodes as a bare JSON integer scalar on the wire.
 */
@JvmInline
@Serializable
public value class AgentId(public val value: Int) : Comparable<AgentId> {
    init {
        require(value >= 0) { "AgentId must be non-negative: $value" }
    }

    override fun compareTo(other: AgentId): Int = value.compareTo(other.value)

    override fun toString(): String = value.toString()
}

/**
 * Strongly typed non-negative identifier of a `request_user_input` prompt local to an Agent.
 *
 * Storage JSON uses a bare integer. BusinessWire encodes this 64-bit value as a decimal
 * string in JSON and as unquoted decimal digits in URL paths.
 */
@JvmInline
@Serializable
public value class AskId(public val value: Long) : Comparable<AskId> {
    public constructor(value: Int) : this(value.toLong())
    init {
        require(value >= 0) { "AskId must be non-negative: $value" }
    }

    override fun compareTo(other: AskId): Int = value.compareTo(other.value)

    override fun toString(): String = value.toString()
}
