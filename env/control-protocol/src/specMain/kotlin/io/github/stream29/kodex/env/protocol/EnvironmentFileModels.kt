package io.github.stream29.kodex.env.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Metadata for a child of the listed directory; [path] addresses the child by its listed name. */
@Serializable
public data class DirectoryEntry(
    public val name: String,
    public val path: String,
    public val kind: FileKind,
    public val sizeBytes: Long? = null,
    public val isSymlink: Boolean = false,
    public val readable: Boolean = true,
)

@Serializable
public enum class FileKind {
    Directory,
    File,
    Other,
}

/** Precondition checked before fetching a write body. */
@Serializable
public sealed interface FileWriteCondition {
    @Serializable
    @SerialName("create_new")
    public data object CreateNew : FileWriteCondition

    @Serializable
    @SerialName("overwrite")
    public data object Overwrite : FileWriteCondition

    /** The existing file must still have this full-file SHA-256 at publication. */
    @Serializable
    @SerialName("if_match")
    public data class IfMatch(
        public val expectedSha256: String,
    ) : FileWriteCondition
}

@Serializable
public enum class FileWriteConflictReason {
    AlreadyExists,
    NotFound,
    RevisionMismatch,
}
