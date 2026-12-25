package io.github.stream29.kodex.agentschedule.contract

public enum class ScheduleRejectionReason {
    AGENT_NOT_FOUND,
    INVALID_SCHEDULE,
    SCHEDULE_NOT_FOUND,
}

public class ScheduleRejection(
    public val reason: ScheduleRejectionReason,
    cause: Throwable? = null,
) : Exception(null, cause)

public fun scheduleRejection(
    reason: ScheduleRejectionReason,
    message: String,
    cause: Throwable? = null,
): IllegalArgumentException = IllegalArgumentException(message, ScheduleRejection(reason, cause = cause))
