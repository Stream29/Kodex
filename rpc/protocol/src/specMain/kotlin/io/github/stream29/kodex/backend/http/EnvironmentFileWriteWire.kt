package io.github.stream29.kodex.backend.http

import kotlinx.serialization.Serializable

/** Maximum size of an editable environment document, measured in original UTF-8 bytes. */
public const val EnvironmentTextMaxBytes: Long = 512L * 1024

@Serializable
public data class EnvironmentFileWrittenWire(
    public val canonicalPath: String,
    public val bytesWritten: Long,
    public val contentSha256: String,
)

@Serializable
public data class EnvironmentFileConflictWire(
    public val reason: EnvironmentFileConflictReasonWire,
    public val actualStat: EnvironmentFileStatWire? = null,
)

@Serializable
public enum class EnvironmentFileConflictReasonWire { NotFound, RevisionMismatch }

@Serializable
public data class EnvironmentFileStatWire(
    public val exists: Boolean,
    public val kind: EnvironmentFileKindWire?,
    public val sizeBytes: Long?,
    public val sha256: String?,
    public val canonicalPath: String? = null,
)

@Serializable
public enum class EnvironmentFileKindWire { File, Directory, Other }
