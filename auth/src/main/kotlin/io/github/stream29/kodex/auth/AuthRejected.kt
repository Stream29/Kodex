package io.github.stream29.kodex.auth

public enum class AuthReason {
    UNAUTHENTICATED,
    BUSY,
}

public class AuthRejected(public val reason: AuthReason, message: String? = null) : Exception(message)
