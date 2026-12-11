package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.agentturn.contract.TurnError

public fun configurationPendingLabel(queued: Boolean, applying: Boolean): String? = when {
    queued -> "Queued for a safe point…"
    applying -> "Applying configuration…"
    else -> null
}

public fun RuntimeConfigurationResult.configurationMessage(): String? = when (this) {
    RuntimeConfigurationResult.Applied -> "Configuration applied."
    is RuntimeConfigurationResult.Rejected -> rejection.message?.takeIf(String::isNotBlank) ?: message
    is RuntimeConfigurationResult.TurnRejected -> error.configurationRejectionMessage()
    is RuntimeConfigurationResult.OutcomeUnknown -> "Configuration outcome unknown. Check the current configuration."
    RuntimeConfigurationResult.Closed -> null
}

/** Replay refusals have their own reasons; they are not busy or compaction failures. */
public fun TurnError.configurationRejectionMessage(): String {
    val headline = when (code) {
        "DIRECT_REPLAY:IncompatibleHistory" -> "The target runner cannot replay this history."
        "DIRECT_REPLAY:UnreadableNativeCheckpoint" -> "The target runner cannot read the saved checkpoint."
        "DIRECT_REPLAY:ContextBudgetExceeded" -> "The replay exceeds the target runner's context budget."
        "CANCELLED", "Cancelled" -> "The configuration change was cancelled."
        "PRECONDITION_FAILED", "PreconditionFailed" -> "A configuration precondition failed."
        "EXECUTION_FAILED", "ExecutionFailed" -> "The configuration change failed during execution."
        "StaleEpoch", "FrontierChanged", "BaselineMismatch" ->
            ReconfigureAgentExecutionRejection.BaselineMismatch.configurationMessage()
        else -> null
    }
    return if (message.isNotBlank()) {
        if (headline == null || message == headline) message else "$headline $message"
    } else headline ?: "Configuration change rejected ($code)."
}

/** A fallback headline when the backend supplies no detail. */
public fun ReconfigureAgentExecutionRejection.configurationMessage(): String = when (this) {
    ReconfigureAgentExecutionRejection.BaselineMismatch -> "The session changed. Review its current configuration and try again."
    ReconfigureAgentExecutionRejection.AgentBusy -> "The current turn is still running. Try again after it finishes."
    ReconfigureAgentExecutionRejection.PendingAskUnanswered -> "Answer the pending questions before changing configuration."
    ReconfigureAgentExecutionRejection.InvalidPath -> "Invalid working directory path."
    ReconfigureAgentExecutionRejection.NotDirectory -> "The selected path is not a directory."
    ReconfigureAgentExecutionRejection.DirectoryUnavailable -> "The selected directory is unavailable."
    ReconfigureAgentExecutionRejection.UnknownEnvironment -> "The selected execution environment was not found."
    ReconfigureAgentExecutionRejection.EnvironmentOffline -> "The selected execution environment is offline."
    ReconfigureAgentExecutionRejection.EnvironmentRevoked -> "The selected execution environment has been revoked."
    ReconfigureAgentExecutionRejection.ProviderUnavailable -> "The selected provider is unavailable."
    ReconfigureAgentExecutionRejection.AcpClientUnavailable -> "The selected ACP client is unavailable."
    ReconfigureAgentExecutionRejection.AcpEnvironmentMismatch -> "The ACP client does not match the selected environment."
    ReconfigureAgentExecutionRejection.CompactionFailed -> "Could not prepare context for the runner change."
    ReconfigureAgentExecutionRejection.Unsupported -> "This configuration change is not supported."
}
