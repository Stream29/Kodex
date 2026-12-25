package io.github.stream29.kodex.backend.http

public fun interface IpAttemptLimiter {
    public suspend fun tryAcquire(ip: String): Boolean
}
