package io.github.stream29.kodex.agentruntime.impl

/**
 * One delegation on the caller's stack. Return means re-read the durable position,
 * not that a write succeeded. Cancellation and lost ownership escape to the lease owner.
 */
internal fun interface RuntimeLayer {
    suspend fun resume()
}
