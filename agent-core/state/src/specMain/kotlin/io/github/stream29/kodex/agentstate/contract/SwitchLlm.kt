package io.github.stream29.kodex.agentstate.contract

public sealed interface SwitchLlmResult {
    public data class Applied(
        public val commitIndex: Long,
        public val compacted: Boolean,
        public val continuationReused: Boolean,
    ) : SwitchLlmResult

    public data class Rejected(
        public val reason: SwitchLlmRejection,
        public val detail: String? = null,
        public val providerUnavailable: ProviderUnavailableException? = null,
    ) : SwitchLlmResult
}

public enum class SwitchLlmRejection {
    FrontierChanged,
    InvalidState,
    TargetUnavailable,
    MigrationFailed,
    Unsupported,
    AcpEnvironmentMismatch,
    InvalidWorkspace,
    MinimumCapacityExceeded,
}
