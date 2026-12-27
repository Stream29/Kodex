package io.github.stream29.kodex.environment.host

import io.github.stream29.kodex.backend.http.boundDiagnostic
import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState

private val EnvironmentCredential = Regex("""(?<![A-Za-z0-9_])(?:kdx_(?:cli_)?[A-Za-z0-9_-]{43}|kdex_enr_[A-Za-z0-9_-]{32})(?![A-Za-z0-9_-])""")

public fun String.protectEnvironmentDiagnostic(): String =
    EnvironmentCredential.replace(protectDiagnosticCredentials(), "[redacted]")

internal fun ExecutionCallId.safeDiagnosticId(): String =
    value.protectEnvironmentDiagnostic().singleLineDiagnostic()

internal fun EnvironmentId.safeDiagnosticId(): String =
    value.protectEnvironmentDiagnostic().singleLineDiagnostic()

internal fun EnvironmentCallOutcome.diagnosticTypeName(): String = when (this) {
    is EnvironmentCallOutcome.Succeeded -> "Succeeded"
    is EnvironmentCallOutcome.ToolError -> "ToolError"
    is EnvironmentCallOutcome.Cancelled -> "Cancelled"
}

internal fun EnvironmentOperation.diagnosticTypeName(): String = when (this) {
    is EnvironmentOperation.SpawnTerminal -> "SpawnTerminal"
    is EnvironmentOperation.WriteTerminal -> "WriteTerminal"
    is EnvironmentOperation.KillTerminal -> "KillTerminal"
    is EnvironmentOperation.ReadTerminalOutput -> "ReadTerminalOutput"
    is EnvironmentOperation.RunOneShotCommand -> "RunOneShotCommand"
    is EnvironmentOperation.ApplyPatch -> "ApplyPatch"
    is EnvironmentOperation.StatFile -> "StatFile"
    is EnvironmentOperation.ListDirectory -> "ListDirectory"
    is EnvironmentOperation.ReadFile -> "ReadFile"
    is EnvironmentOperation.WriteFile -> "WriteFile"
    is EnvironmentOperation.CreateDirectory -> "CreateDirectory"
    is EnvironmentOperation.MoveFile -> "MoveFile"
    is EnvironmentOperation.DeleteFile -> "DeleteFile"
    is EnvironmentOperation.OpenFileLocally -> "OpenFileLocally"
    is EnvironmentOperation.ScanEnvironmentContext -> "ScanEnvironmentContext"
    is EnvironmentOperation.InvokeEnvironmentHook -> "InvokeEnvironmentHook"
    is EnvironmentOperation.McpCallTool -> "McpCallTool"
    is EnvironmentOperation.McpReconnect -> "McpReconnect"
    EnvironmentOperation.ProbeShells -> "ProbeShells"
}

internal fun RemoteCallState.diagnosticTypeName(): String = when (this) {
    is RemoteCallState.Succeeded -> "Succeeded"
    is RemoteCallState.FailedNotDispatched -> "FailedNotDispatched"
    is RemoteCallState.FailedToolError -> "FailedToolError"
    is RemoteCallState.CancelledByBackend -> "CancelledByBackend"
    is RemoteCallState.FailedDisconnectedUnknownOutcome -> "FailedDisconnectedUnknownOutcome"
}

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
 * Typed outcome returned by [EnvironmentFileSystem].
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

        /** Diagnostics must never perform a second owner lookup after a possibly effective call. */
        public fun workspaceToolMessage(channel: EnvironmentChannel): String {
            val name = channel.inventory.snapshot(currentUser())
                .firstOrNull { it.environmentId == environmentId }
                ?.displayName?.trim()?.takeIf(String::isNotEmpty)
                ?.protectEnvironmentDiagnostic()?.singleLineDiagnostic()
            val label = name?.let { "display name '$it'" } ?: "display name unavailable"
            return "$agentFacingMessage (Target ${environmentId.safeDiagnosticId()}: $label.)"
        }
    }
}

public interface EnvironmentDiagnostics {
    public fun forLog(failure: Throwable): Throwable
    public fun describe(failure: Throwable): String
}

internal fun expectedGenerationNotDispatched(
    environmentId: EnvironmentId,
    expectedGeneration: ConnectionGeneration,
    currentGeneration: ConnectionGeneration?,
): RemoteCallState.FailedNotDispatched = RemoteCallState.FailedNotDispatched(
    NotDispatchedReason.EnvironmentOffline,
    if (currentGeneration == null) {
        "Environment '${environmentId.value}' has no active connection at expected generation ${expectedGeneration.value}."
    } else {
        "Environment '${environmentId.value}' connection generation changed before dispatch " +
            "(expected ${expectedGeneration.value}, current ${currentGeneration.value})."
    },
)
