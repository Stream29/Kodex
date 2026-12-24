package io.github.stream29.kodex.env.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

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

    /** Match both the exact canonical request path and the existing regular file's full SHA-256. */
    @Serializable
    @SerialName("if_canonical_match")
    public data class IfCanonicalMatch(
        public val expectedSha256: String,
    ) : FileWriteCondition
}

@Serializable
public enum class FileWriteConflictReason {
    AlreadyExists,
    NotFound,
    RevisionMismatch,
}
