package io.github.stream29.kodex.acp.contract

import kotlinx.serialization.Serializable

/** Queue admission, not confirmation of transport delivery. Reusing the ID never replaces its input. */
@Serializable
public data class AcpSubmitReceipt(
    public val sessionId: AcpSessionId,
    public val commandId: String,
    public val accepted: Boolean,
)

/** A caller-generated ID, safe to use as a path segment. */
public fun isAcpSubmitCommandId(value: String): Boolean =
    value.length in 1..128 && value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' || it == '.' } &&
        value != "." && value != ".."
