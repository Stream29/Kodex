package io.github.stream29.kodex.rpc.models

import kotlinx.serialization.Serializable

/**
 * Compare a candidate and the frozen original list against the backend's configured path spellings.
 * Inputs retain their spelling; the caller owns trimming new input, duplicate selection, merging
 * and CAS. [launchBaseDirectory] is retained in the request for compatibility; lexical
 * comparison doesn't use it, and relative custom roots are not resolved.
 * This read-only query never opens source files, rewrites old entries or admits a settings write.
 */
@Serializable
public data class ContextPathQuery(
    public val candidate: String,
    public val originalPaths: List<String>,
    public val launchBaseDirectory: String,
)
