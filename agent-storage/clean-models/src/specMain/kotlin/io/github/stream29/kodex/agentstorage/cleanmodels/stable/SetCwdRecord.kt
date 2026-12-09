package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** Internal workspace reference carried by `StableSetCwd`, not a provider argument. */
@Serializable
public data class SetCwdWorkspace(
    @SerialName("environment_id")
    public val environmentId: String,
    public val path: String,
) {
    public fun toJson(): JsonObject = buildJsonObject {
        put("environment_id", JsonPrimitive(environmentId))
        put("path", JsonPrimitive(path))
    }
}

/** Closed, safe reasons; never interpolate an exception, requested name, raw path or ID. */
@Serializable
public enum class SetCwdFailure(public val description: String) {
    InvalidSyntax("Expected exactly one string argument, cwd, in the form <env_name>:<path>."),
    UnknownEnvironment("No environment is registered with that exact name."),
    AmbiguousEnvironment("Multiple environments are registered with that exact name."),
    Offline("The target daemon is offline."),
    Revoked("The target daemon has been revoked."),
    InvalidPath("The requested directory is invalid."),
    InvalidCrossEnvironmentPath("Cross-environment switches require an absolute path or ~ on the target daemon."),
    InvalidRelativeBase("The current working directory cannot be used to resolve a relative path."),
    NotDirectory("The requested path does not exist or is not a directory."),
    DirectoryUnavailable("The daemon could not validate the requested directory."),
    ConnectionChanged("The target daemon disconnected or reconnected during validation. Retry only if still authorized."),
    WorkspaceChanged("The workspace changed during validation. Retry only if still authorized."),
    Rejected("Workspace change rejected. Only a root Agent can switch environments."),
    Unsupported("This Agent does not support workspace changes."),
}

/** Built-in tools are unnamespaced; MCP tools are namespaced even if the local name matches. */
public fun isBuiltinSetCwd(name: String, namespace: String?): Boolean = name == "set_cwd" && namespace.isNullOrBlank()
