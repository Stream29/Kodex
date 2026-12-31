package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Shared contract constants for deterministic 422 `NotApplied` rejection codes
 * ([BusinessErrorCode.INPUT_REJECTED], [BusinessErrorCode.TARGET_REJECTED]) used when exclusive
 * command attempts reject input or target preconditions before beginning writes, avoiding
 * downgrade to `Unconfirmed` under `INVALID_REQUEST`.
 */
public object BusinessRejectionContract {
    public const val InputRejectedCode: String = "INPUT_REJECTED"
    public const val TargetRejectedCode: String = "TARGET_REJECTED"
    public const val RejectionStatus: Int = 422
}

/**
 * Closed set of safe, machine-readable reasons for 422 `INPUT_REJECTED` (`NotApplied`) errors.
 * Never carries raw input values, paths, file contents, or secrets.
 */
@Serializable
public enum class BusinessInputRejectionReason {
    @SerialName("invalid_file_utf8")
    InvalidFileUtf8,

    @SerialName("file_too_large")
    FileTooLarge,

    @SerialName("disallowed_file_source")
    DisallowedFileSource,

    @SerialName("relative_path_requires_environment")
    RelativePathRequiresEnvironment,

    @SerialName("path_not_absolute_on_environment")
    PathNotAbsoluteOnEnvironment,

    @SerialName("invalid_file_path")
    InvalidFilePath,

    @SerialName("invalid_json_payload")
    InvalidJsonPayload,

    @SerialName("invalid_json_object")
    InvalidJsonObject,

    @SerialName("invalid_arguments")
    InvalidArguments,

    @SerialName("invalid_cwd")
    InvalidCwd,

    @SerialName("invalid_model_configuration")
    InvalidModelConfiguration,

    @SerialName("invalid_schedule_expression")
    InvalidScheduleExpression,

    @SerialName("invalid_image_format")
    InvalidImageFormat,

    @SerialName("image_too_large")
    ImageTooLarge,

    @SerialName("empty_input")
    EmptyInput,

    @SerialName("invalid_ask_payload")
    InvalidAskPayload,

    @SerialName("duplicate_event_id")
    DuplicateEventId,

    @SerialName("timeout_required")
    TimeoutRequired,

    @SerialName("event_id_required")
    EventIdRequired,

    @SerialName("mutually_exclusive_options")
    MutuallyExclusiveOptions,
}

/**
 * Closed set of safe, machine-readable reasons for 422 `TARGET_REJECTED` (`NotApplied`) errors.
 * Never carries raw target paths, credentials, or cross-tenant identifiers.
 */
@Serializable
public enum class BusinessTargetRejectionReason {
    @SerialName("missing_target")
    MissingTarget,

    @SerialName("non_root_target")
    NonRootTarget,

    @SerialName("invalid_caller_hint")
    InvalidCallerHint,

    @SerialName("invalid_source")
    InvalidSource,

    @SerialName("unknown_environment")
    UnknownEnvironment,

    @SerialName("ambiguous_environment")
    AmbiguousEnvironment,

    @SerialName("environment_required")
    EnvironmentRequired,

    @SerialName("environment_revoked")
    EnvironmentRevoked,

    @SerialName("environment_offline")
    EnvironmentOffline,

    @SerialName("ambiguous_cwd")
    AmbiguousCwd,

    @SerialName("hook_not_found")
    HookNotFound,

    @SerialName("unknown_tool")
    UnknownTool,

    @SerialName("no_active_work")
    NoActiveWork,

    @SerialName("stop_target_changed")
    StopTargetChanged,

    @SerialName("mcp_server_auth_required")
    McpServerAuthRequired,

    @SerialName("mcp_server_not_ready")
    McpServerNotReady,

    @SerialName("mcp_server_environment_offline")
    McpServerEnvironmentOffline,

    @SerialName("mcp_server_connection_failed")
    McpServerConnectionFailed,

    @SerialName("mcp_server_closed")
    McpServerClosed,

    @SerialName("mcp_server_unavailable")
    McpServerUnavailable,
}

/**
 * Structured `BusinessError.details` payload paired with `INPUT_REJECTED` or `TARGET_REJECTED`
 * (HTTP 422, `BusinessEffect.NotApplied`).
 */
@Serializable
public sealed interface BusinessRejectionDetail {
    public val phase: String?
    public val errorCode: BusinessErrorCode

    @Serializable
    @SerialName("input_rejected")
    public data class Input(
        public val reason: BusinessInputRejectionReason,
        public val field: String? = null,
        override val phase: String? = null,
    ) : BusinessRejectionDetail {
        override val errorCode: BusinessErrorCode get() = BusinessErrorCode.INPUT_REJECTED

        init {
            require(field == null || field.isNotBlank()) { "Rejection detail field must not be blank." }
            require(phase == null || phase.isNotBlank()) { "Rejection detail phase must not be blank." }
        }
    }

    @Serializable
    @SerialName("target_rejected")
    public data class Target(
        public val reason: BusinessTargetRejectionReason,
        override val phase: String? = null,
    ) : BusinessRejectionDetail {
        override val errorCode: BusinessErrorCode get() = BusinessErrorCode.TARGET_REJECTED

        init {
            require(phase == null || phase.isNotBlank()) { "Rejection detail phase must not be blank." }
        }
    }
}
