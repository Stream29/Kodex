package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.backend.http.boundDiagnostic
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.RemoteCallState

private val EnvironmentCredential = Regex("""(?<![A-Za-z0-9_])(?:kdx_(?:cli_)?[A-Za-z0-9_-]{43}|kdex_enr_[A-Za-z0-9_-]{32})(?![A-Za-z0-9_-])""")

internal fun String.protectEnvironmentDiagnostic(): String =
    EnvironmentCredential.replace(protectDiagnosticCredentials(), "[redacted]")

/** Safe diagnostic context for one connection generation; not a new wire state. */
internal data class EnvironmentDisconnect(
    val reason: DisconnectReason,
    val details: String? = null,
) {
    fun describe(environmentId: EnvironmentId, generation: ConnectionGeneration): String =
        "Remote environment '${environmentId.value}' disconnected (generation ${generation.value}, reason=$reason)." +
            details?.let { " ${it.protectEnvironmentDiagnostic().boundDiagnostic()}" }.orEmpty()
}

/**
 * Typed outcome returned by [RemoteEnvironmentExecutionGateway].
 */
public sealed interface RemoteExecutionResult<out T> {
    public data class Success<out T>(
        public val value: T,
    ) : RemoteExecutionResult<T>

    public data class Failure(
        public val state: RemoteCallState,
        public val environmentId: EnvironmentId,
        public val agentFacingMessage: String,
    ) : RemoteExecutionResult<Nothing> {
        public val sideEffectsPossible: Boolean
            get() = state.sideEffectsPossible
    }
}
