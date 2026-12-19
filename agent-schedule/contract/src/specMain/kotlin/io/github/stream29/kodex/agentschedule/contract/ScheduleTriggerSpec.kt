@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentschedule.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Mutually exclusive schedule trigger specification evaluated against the scheduler authority's clock.
 */
@Serializable
public sealed interface ScheduleTriggerSpec {
    @Serializable
    @SerialName("at")
    public data class At(public val triggerAt: Instant) : ScheduleTriggerSpec

    @Serializable
    @SerialName("delay")
    public data class DelaySeconds(public val seconds: Long) : ScheduleTriggerSpec {
        init {
            require(seconds > 0L) { "Schedule delay must be a positive number of seconds: $seconds" }
        }
    }

    /** Validated by the backend when resolving the trigger, including blank expressions. */
    @Serializable
    @SerialName("cron")
    public data class Cron(public val expression: String) : ScheduleTriggerSpec
}
