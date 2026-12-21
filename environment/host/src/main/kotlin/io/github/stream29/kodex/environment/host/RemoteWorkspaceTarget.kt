package io.github.stream29.kodex.environment.host

import io.github.stream29.kodex.env.protocol.CwdEnvironmentMatch
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.matchEnvironment
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName


public data class RemoteWorkspaceTarget(
    public val environmentId: EnvironmentId,
    public val cwd: String,
    public val gateway: EnvironmentFileSystem?,
)

public sealed interface RequestedEnvironmentResolution {
    public data class Matched(public val descriptor: EnvironmentDescriptor) : RequestedEnvironmentResolution
    public data class Failure(public val message: String) : RequestedEnvironmentResolution
}

/** Legacy resolver dedicated to `apply_patch`'s `*** Environment ID:` protocol: accepts an exact ID first, then a unique display name, then a unique hostname. */
public fun Iterable<EnvironmentDescriptor>.resolveRequestedEnvironment(requested: String): RequestedEnvironmentResolution {
    fun failure(reason: String) = RequestedEnvironmentResolution.Failure(
        "FAILED_NOT_DISPATCHED: $reason; command was NOT dispatched and no side effects occurred.",
    )
    val query = try {
        normalizeOptionalEnvironmentDisplayName(requested)
    } catch (_: IllegalArgumentException) {
        null
    } ?: return failure("Environment is invalid")
    var revoked = false
    fun EnvironmentDescriptor.alias(value: String): String? {
        if (status != EnvironmentStatus.Revoked) return value.trim()
        if (value.trim().equals(query, ignoreCase = true)) revoked = true
        return null
    }
    val byName = matchEnvironment(query, id = { it.environmentId.value }, ignoreCase = true) { it.alias(it.displayName) }
    val match = when (byName) {
        is CwdEnvironmentMatch.Unique -> byName.environment
        CwdEnvironmentMatch.Ambiguous -> return failure("Environment name '$query' is ambiguous; specify an exact environment ID")
        CwdEnvironmentMatch.Unknown -> when (val host = matchEnvironment(query, ignoreCase = true) { it.alias(it.hostname) }) {
            is CwdEnvironmentMatch.Unique -> host.environment
            CwdEnvironmentMatch.Ambiguous -> return failure("Environment hostname '$query' is ambiguous; specify an exact environment ID")
            CwdEnvironmentMatch.Unknown -> null
        }
    }
    return when {
        match == null && !revoked -> failure("Unknown environment '$query'")
        match == null || match.status == EnvironmentStatus.Revoked -> failure("Environment '$query' is revoked")
        else -> RequestedEnvironmentResolution.Matched(match)
    }
}

public fun offlineGatewayFailureMessage(environmentId: EnvironmentId): String =
    formatRemoteCallFailureForAgent(
        environmentId = environmentId,
        state = RemoteCallState.FailedNotDispatched(
            reason = NotDispatchedReason.EnvironmentOffline,
            message = "EnvironmentConnectionHub is not attached or environment '${environmentId.value}' is offline.",
        ),
    )

public fun resolveRemoteSubpath(baseWorkdir: String, overrideWorkdir: String?): String {
    val sub = overrideWorkdir?.trim()?.takeIf(String::isNotEmpty) ?: return baseWorkdir
    if (isRemoteAbsoluteOrHome(sub)) return sub
    val separator = if ('\\' in baseWorkdir && '/' !in baseWorkdir) "\\" else "/"
    val trimmedBase = baseWorkdir.trimEnd('/', '\\')
    return if (trimmedBase.isEmpty()) "$separator$sub" else "$trimmedBase$separator$sub"
}

private fun isRemoteAbsoluteOrHome(path: String): Boolean =
    path.startsWith("/") ||
        path == "~" ||
        path.startsWith("~/") ||
        path.startsWith("~\\") ||
        path.startsWith("\\\\") ||
        (path.length >= 3 && path[0].isLetter() && path[1] == ':' && (path[2] == '\\' || path[2] == '/'))
