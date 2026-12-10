package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection

public fun configurationPendingLabel(queued: Boolean, applying: Boolean): String? = when {
    queued -> "Queued for a safe point…"
    applying -> "Applying configuration…"
    else -> null
}

public fun RuntimeConfigurationResult.configurationMessage(): String? = when (this) {
    RuntimeConfigurationResult.Applied -> "Configuration applied."
    is RuntimeConfigurationResult.Rejected -> message
    is RuntimeConfigurationResult.TurnRejected -> error.message
    is RuntimeConfigurationResult.OutcomeUnknown -> "Configuration outcome unknown. Check the current configuration."
    RuntimeConfigurationResult.Closed -> null
}

/** Only typed reasons are rendered; remote diagnostic messages are not UI copy. */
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
