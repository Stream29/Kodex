package io.github.stream29.kodex.auth

public enum class AuthReason {
    UNAUTHENTICATED,
    FORBIDDEN,
    LAST_OWNER_PROTECTED,
    INVALID_INVITATION,
    RATE_LIMITED,
    BUSY,
}

public class AuthRejected(public val reason: AuthReason, message: String? = null) : Exception(message)
