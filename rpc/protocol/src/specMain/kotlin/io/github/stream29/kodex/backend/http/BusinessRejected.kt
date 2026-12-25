package io.github.stream29.kodex.backend.http

public enum class BusinessSseLimitReason { CredentialFull, InstanceFull, FrameBudget, SlowWriter }

public class BusinessRejected(
    public val code: BusinessErrorCode,
    public val effect: BusinessEffect? = null,
    public val sseLimit: BusinessSseLimitReason? = null,
    message: String? = null,
    cause: Throwable? = null,
    public val details: String? = null,
    /** For HTTP Retry-After and the device poll error's retry_after_seconds detail. */
    public val retryAfterSeconds: Int? = null,
) : Exception(message, cause)

public fun rejectBusiness(code: BusinessErrorCode, message: String? = null, cause: Throwable? = null): Nothing =
    throw BusinessRejected(code, BusinessEffect.NotApplied, message = message, cause = cause)
