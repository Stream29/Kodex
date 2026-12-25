package io.github.stream29.kodex.backend.http

import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemResponse
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.environment.host.EnvironmentRejected
import io.github.stream29.kodex.environment.host.RedeemEnrollmentResult

public fun RedeemEnrollmentResult.requireRedeemed(): EnvironmentEnrollmentRedeemResponse = when (this) {
    is RedeemEnrollmentResult.Redeemed -> response
    RedeemEnrollmentResult.InvalidOrExpired -> rejectBusiness(BusinessErrorCode.INVALID_ACCESS_TARGET)
    RedeemEnrollmentResult.RateLimited -> rejectBusiness(BusinessErrorCode.RATE_LIMITED)
}

public fun EnvironmentRejected.toBusinessRejected(): BusinessRejected = when (this) {
    is EnvironmentRejected.InvalidId ->
        BusinessRejected(BusinessErrorCode.INVALID_REQUEST, BusinessEffect.NotApplied, message = message, cause = cause)
    is EnvironmentRejected.Offline ->
        BusinessRejected(BusinessErrorCode.UNAVAILABLE, BusinessEffect.NotApplied, message = message)
    is EnvironmentRejected.Value -> {
        val code = when (val terminal = result.state) {
            is RemoteCallState.FailedToolError -> when (terminal.code) {
                "RESULT_TYPE_MISMATCH", "FILE_TRANSFER_FAILED" -> BusinessErrorCode.INTERNAL
                "FILE_TRANSFER_TIMEOUT" -> BusinessErrorCode.DEADLINE_EXCEEDED
                else -> BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY
            }
            else -> BusinessErrorCode.UNAVAILABLE
        }
        val effect = if (sideEffecting && result.sideEffectsPossible) BusinessEffect.Unknown else BusinessEffect.NotApplied
        BusinessRejected(code, effect, message = message)
    }
    is EnvironmentRejected.ConditionalWrite -> {
        val (code, effect) = when (val terminal = result.state) {
            is RemoteCallState.FailedNotDispatched -> BusinessErrorCode.UNAVAILABLE to BusinessEffect.NotApplied
            is RemoteCallState.FailedToolError -> when (terminal.code) {
                "FILE_WRITE_PATH_REJECTED" -> BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY to BusinessEffect.NotApplied
                "FILE_TRANSFER_LIMIT_EXCEEDED" -> BusinessErrorCode.REQUEST_TOO_LARGE to BusinessEffect.NotApplied
                "FILE_TRANSFER_TIMEOUT" -> BusinessErrorCode.DEADLINE_EXCEEDED to BusinessEffect.Unknown
                else -> BusinessErrorCode.UNAVAILABLE to BusinessEffect.Unknown
            }
            else -> BusinessErrorCode.UNAVAILABLE to BusinessEffect.Unknown
        }
        BusinessRejected(code, effect, message = message)
    }
}
