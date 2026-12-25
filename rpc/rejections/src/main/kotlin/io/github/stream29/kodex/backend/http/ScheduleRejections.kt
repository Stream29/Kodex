package io.github.stream29.kodex.backend.http

import io.github.stream29.kodex.agentschedule.contract.ScheduleRejection
import io.github.stream29.kodex.agentschedule.contract.ScheduleRejectionReason

public fun ScheduleRejection.toBusinessRejected(): BusinessRejected = BusinessRejected(
    when (reason) {
        ScheduleRejectionReason.AGENT_NOT_FOUND -> BusinessErrorCode.AGENT_NOT_FOUND
        ScheduleRejectionReason.INVALID_SCHEDULE -> BusinessErrorCode.INVALID_SCHEDULE
        ScheduleRejectionReason.SCHEDULE_NOT_FOUND -> BusinessErrorCode.SCHEDULE_NOT_FOUND
    },
    BusinessEffect.NotApplied,
    message = message,
    cause = cause,
)
