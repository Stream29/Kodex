package io.github.stream29.kodex.backend.http

import io.github.stream29.kodex.auth.*

public fun AuthRejected.toBusinessRejected(): BusinessRejected = BusinessRejected(
    code = when (reason) {
        AuthReason.UNAUTHENTICATED -> BusinessErrorCode.UNAUTHENTICATED
        AuthReason.FORBIDDEN -> BusinessErrorCode.FORBIDDEN
        AuthReason.INVALID_INPUT -> BusinessErrorCode.INVALID_REQUEST
        AuthReason.LOGIN_IDENTITY_UNAVAILABLE -> BusinessErrorCode.RESOURCE_NAME_CONFLICT
        AuthReason.LAST_OWNER_PROTECTED -> BusinessErrorCode.LAST_OWNER_PROTECTED
        AuthReason.INVALID_INVITATION -> BusinessErrorCode.INVALID_INVITATION
        AuthReason.EMAIL_VERIFICATION_DISABLED -> BusinessErrorCode.EMAIL_VERIFICATION_DISABLED
        AuthReason.RATE_LIMITED -> BusinessErrorCode.RATE_LIMITED
        AuthReason.BUSY -> BusinessErrorCode.BUSY
        AuthReason.IP_ATTEMPT_UNAVAILABLE -> BusinessErrorCode.UNAVAILABLE
    },
    effect = BusinessEffect.NotApplied,
    message = message,
)

public fun AuthService.Outcome.requireLoginAllowed() {
    when (this) {
        AuthService.Outcome.Allowed -> Unit
        AuthService.Outcome.Invalid -> rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        AuthService.Outcome.Limited -> rejectBusiness(BusinessErrorCode.RATE_LIMITED)
        AuthService.Outcome.Busy -> rejectBusiness(BusinessErrorCode.BUSY)
    }
}

public fun DeviceAuthPoll.requireClaimedToken(): IssuedDeviceToken = when (this) {
    is DeviceAuthPoll.Claimed -> issued
    DeviceAuthPoll.Pending -> rejectBusiness(BusinessErrorCode.DEVICE_AUTH_PENDING)
    DeviceAuthPoll.Expired -> rejectBusiness(BusinessErrorCode.DEVICE_AUTH_EXPIRED)
    DeviceAuthPoll.Denied -> rejectBusiness(BusinessErrorCode.DEVICE_AUTH_DENIED)
    is DeviceAuthPoll.SlowDown -> throw BusinessRejected(
        BusinessErrorCode.DEVICE_AUTH_SLOW_DOWN, BusinessEffect.NotApplied, retryAfterSeconds = retryAfterSeconds,
    )
}
