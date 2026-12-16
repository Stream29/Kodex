package io.github.stream29.kodex.utils.rpcexception

/**
 * The cache nonce supplied to a timeline query or history command no longer matches.
 *
 * Replacement cache nonces arrive through the metadata subscription, not this exception.
 * Reads may be reconsidered after cache invalidation; destructive or creating commands
 * must not be automatically rebound to a replacement cache nonce and retried.
 */
public class CacheNonceMismatch(cause: Throwable? = null) : Exception("History cache nonce mismatch.", cause)
