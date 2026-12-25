package io.github.stream29.kodex.backend.http

import io.github.stream29.kodex.agentsession.AgentOperationRejected
import io.github.stream29.kodex.agentsession.SessionRejectionReason

public fun AgentOperationRejected.toBusinessRejected(): BusinessRejected = BusinessRejected(
    when (reason) {
        SessionRejectionReason.AGENT_NOT_INITIALIZED -> BusinessErrorCode.AGENT_NOT_INITIALIZED
        SessionRejectionReason.ASK_ALREADY_ANSWERED -> BusinessErrorCode.ASK_ALREADY_ANSWERED
        SessionRejectionReason.ASK_UNAVAILABLE -> BusinessErrorCode.ASK_UNAVAILABLE
        SessionRejectionReason.CACHE_NONCE_MISMATCH -> BusinessErrorCode.CACHE_NONCE_MISMATCH
        SessionRejectionReason.CONTROL_PAYLOAD_CONFLICT -> BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT
        SessionRejectionReason.FORBIDDEN -> BusinessErrorCode.FORBIDDEN
        SessionRejectionReason.FORK_NOT_ALLOWED -> BusinessErrorCode.FORK_NOT_ALLOWED
        SessionRejectionReason.INVALID_HISTORY_BOUNDARY -> BusinessErrorCode.INVALID_HISTORY_BOUNDARY
        SessionRejectionReason.INVALID_REQUEST -> BusinessErrorCode.INVALID_REQUEST
        SessionRejectionReason.REVERT_CLOCK_MISMATCH -> BusinessErrorCode.REVERT_CLOCK_MISMATCH
        SessionRejectionReason.TURN_BUSY -> BusinessErrorCode.TURN_BUSY
        SessionRejectionReason.UNAVAILABLE -> BusinessErrorCode.UNAVAILABLE
    },
    BusinessEffect.NotApplied,
    message = message,
    cause = this,
)
