package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode

/**
 * Classification attached to the exact legacy IllegalArgumentException. kRPC restores the
 * original exception by its exact class (not by superclass), so do not throw this marker itself.
 */
public class GlobalOperationRejected internal constructor(
    public val code: BusinessErrorCode,
    public val effect: BusinessEffect,
    cause: Throwable? = null,
) : Exception(null, cause)

internal fun globalRejection(
    code: BusinessErrorCode,
    message: String,
    effect: BusinessEffect = BusinessEffect.NotApplied,
    cause: Throwable? = null,
): IllegalArgumentException = IllegalArgumentException(message, GlobalOperationRejected(code, effect, cause))
