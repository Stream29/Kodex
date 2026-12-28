package io.github.stream29.kodex.openai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/**
 * Stable OpenAI/Codex model identifier used on request wires and model catalogs.
 */
@JvmInline
@Serializable
public value class OpenAiModelId(public val value: String) {
    init {
        require(value.isNotBlank()) { "OpenAI model id must not be blank." }
    }

    override fun toString(): String = value
}

/**
 * Special OpenAI routing choices. Standard routing omits the request field.
 *
 * A selection records requested routing, not account entitlement or the tier
 * actually reported by the provider. [Ultrafast] is an explicit opt-in to
 * higher usage and requires model and account access; it is independent of
 * [ReasoningEffort].
 *
 * @property requestValue Wire value accepted by the Responses API.
 */
@Serializable
public enum class ServiceTier(public val requestValue: String) {
    @SerialName("priority")
    Fast("priority"),

    @SerialName("flex")
    Flex("flex"),

    @SerialName("ultrafast")
    Ultrafast("ultrafast"),
}
