package io.github.stream29.kodex.auth

public enum class AuthReason {
    UNAUTHENTICATED,
    FORBIDDEN,
    INVALID_INPUT,
    LOGIN_IDENTITY_UNAVAILABLE,
    LAST_OWNER_PROTECTED,
    INVALID_INVITATION,
    EMAIL_VERIFICATION_DISABLED,
    RATE_LIMITED,
    BUSY,
    IP_ATTEMPT_UNAVAILABLE,
}

public class AuthRejected(public val reason: AuthReason, message: String? = null) : Exception(message)
