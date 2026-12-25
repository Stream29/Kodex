package io.github.stream29.kodex.rpc.models

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Read-only path observation on the selected daemon, using its OS path syntax and home.
 * Relative paths can be anchored to a canonical [launchBaseDirectory] on that daemon.
 */
@Serializable
public data class DirectoryQuery(
    public val path: String,
    public val launchBaseDirectory: String,
)

/** Structured failure classification; non-credential diagnostic details travel in `Failure.details`. */
@Serializable
public enum class DirectoryQueryFailure {
    InvalidPath, InvalidLaunchBase, HomeDirectoryUnavailable, NotDirectory, FileSystem, LimitExceeded,
    EnvironmentRequired, UnknownEnvironment, EnvironmentOffline, EnvironmentRevoked,
}

@Serializable
public sealed interface DirectoryValidationResult {
    @Serializable
    @SerialName("directory")
    public data class Directory(public val path: String) : DirectoryValidationResult

    @Serializable
    @SerialName("failure")
    public data class Failure(
        public val reason: DirectoryQueryFailure,
        /**
         * Optional device path to try, not a guarantee of access. [DirectoryQueryFailure.NotDirectory]
         * can report a missing path's nearest existing directory or an unreadable directory's
         * logical parent. Use the supplied path as-is, without deriving it from the request.
         */
        public val parentDirectory: String? = null,
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val details: String? = null,
    ) : DirectoryValidationResult, EnvironmentEntriesResult
}
