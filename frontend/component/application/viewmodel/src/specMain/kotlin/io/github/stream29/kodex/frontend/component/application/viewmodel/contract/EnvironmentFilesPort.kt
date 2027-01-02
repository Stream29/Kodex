package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.rpc.models.EnvironmentDirectoryPage
import io.github.stream29.kodex.rpc.models.EnvironmentEntryKind
import io.github.stream29.kodex.rpc.models.EnvironmentFileOpenLocalResult

/** Request address of a file on a specific execution environment. */
public data class EnvironmentFileLocation(
    public val environmentId: String,
    public val path: String,
)

/** Validation condition for reading an environment file. */
public sealed interface FileReadCondition {
    /** One-off read without metadata versioning. */
    public data object Once : FileReadCondition

    /** Read full content and request a metadata validator when the environment supplies one. */
    public data object Observe : FileReadCondition

    /** Read only if the environment's current metadata validator differs from [version]. */
    public data class IfChanged(public val version: String) : FileReadCondition {
        init {
            require(version.isNotEmpty()) { "File version must not be empty." }
        }
    }
}

/** Result of reading an environment file through [EnvironmentFileReader]. */
public sealed interface EnvironmentFileRead {
    public data class Content(
        public val payload: EnvironmentFilePayload,
        public val version: String? = null,
    ) : EnvironmentFileRead

    public data object Unchanged : EnvironmentFileRead
}

/** Read-only file access scoped to an authenticated user's registered environments. */
public interface EnvironmentFileReader {
    /**
     * Reads one file at [location]. Null [maxBytes] selects the receiver's normal preview budget;
     * an explicit budget cannot raise its limits.
     */
    public suspend fun read(
        location: EnvironmentFileLocation,
        maxBytes: Long? = null,
        condition: FileReadCondition = FileReadCondition.Once,
    ): EnvironmentFileRead
}

/** Convenience one-off file read using [FileReadCondition.Once]. */
public suspend fun EnvironmentFileReader.readFile(
    location: EnvironmentFileLocation,
    maxBytes: Long? = null,
): EnvironmentFilePayload = when (val result = read(location, maxBytes = maxBytes, condition = FileReadCondition.Once)) {
    is EnvironmentFileRead.Content -> result.payload
    EnvironmentFileRead.Unchanged -> error("Unconditional file read returned Unchanged for ${location.path}.")
}

/**
 * Environment file previews, conditional text saves and explicit opens on the original device.
 * Requests must not fall back to a different environment.
 */
public interface EnvironmentFilesPort : EnvironmentFileReader {
    public suspend fun listEntries(
        environmentId: String,
        directory: String,
        workingDirectory: String? = null,
        maxEntries: Int = 500,
    ): EnvironmentDirectoryPage

    /**
     * Replace [canonicalPath] on the original device [environmentId] with [bytes] only if the
     * existing file still resolves to [canonicalPath] and matches [expectedSha256], the SHA-256
     * of the original bytes.
     * Verify [EnvironmentFileWriteResult.Written] against this submission before accepting it.
     * Cancellation may abort local transport but does not guarantee rollback on the device.
     * An exception does not prove the write was skipped. Without confirmation, treat the
     * outcome as unknown and never retry automatically.
     *
     * @throws kotlinx.coroutines.CancellationException when cancellation of this call is observed.
     * @throws Exception when request or receipt processing (including decoding) fails without a result.
     */
    public suspend fun writeText(
        environmentId: String,
        canonicalPath: String,
        expectedSha256: String,
        bytes: ByteArray,
    ): EnvironmentFileWriteResult

    /** Dispatches once on user request; a started result does not mean the file was displayed. */
    public suspend fun openLocally(
        environmentId: String,
        path: String,
        workingDirectory: String? = null,
    ): EnvironmentFileOpenLocalResult

    /**
     * Resolves an admitted, attribute-decoded relative module script `src` [reference] against the
     * canonical HTML path [htmlPath] to produce a browser-serialized address key for identity
     * comparison within a single HTML preview bundle.
     *
     * Pure synchronous computation with no I/O or DOM access; never use the returned key for file
     * reads or authorization. Inputs outside the admitted relative path domain (protocols,
     * scheme-relative URLs, or absolute paths) are unsupported; admitted inputs have no defined
     * exception contract.
     */
    public fun htmlModuleAddress(htmlPath: String, reference: String): String

    /**
     * Trusted, non-blank, tag-free synchronous JavaScript body compiled by `:app-web-preview-head`
     * used to restore hoisted `<head>` attributes after the preview CSP and referrer policy tags.
     *
     * Pure synchronous read with no I/O or DOM access; never accepts author input.
     */
    public val htmlHeadRestoreScript: String
}

public sealed interface EnvironmentFileWriteResult {
    /**
     * The server's decoded receipt, not proof of a match. Implementations must not fill in or
     * replace fields with request values. Consumers must compare the canonical path, byte count
     * and SHA-256 with the submitted path and bytes. Treat any mismatch as [OutcomeUnknown].
     */
    public data class Written(
        val canonicalPath: String, val bytesWritten: Long, val contentSha256: String,
    ) : EnvironmentFileWriteResult

    public data class Conflict(
        val reason: EnvironmentFileConflictReason, val actualStat: EnvironmentFileStat?,
    ) : EnvironmentFileWriteResult

    public data class NotApplied(val message: String) : EnvironmentFileWriteResult
    public data class OutcomeUnknown(val message: String) : EnvironmentFileWriteResult
}

public enum class EnvironmentFileConflictReason { NotFound, RevisionMismatch }

/**
 * Actual metadata observed for a conditional write conflict
 * ([EnvironmentFileWriteResult.Conflict.actualStat]). [canonicalPath] carries only the canonical
 * target proven by that observation, or null when absent or unproven; it is never filled from the
 * request path and must not be normalized.
 */
public data class EnvironmentFileStat(
    val exists: Boolean, val kind: EnvironmentEntryKind?, val sizeBytes: Long?, val sha256: String?,
    val canonicalPath: String? = null,
)

/** The read receiver proved that the requested path is absent or no longer a readable file. */
public class EnvironmentFileUnavailableException(
    public val reason: EnvironmentFileConflictReason,
    message: String,
) : Exception(message)

public enum class EnvironmentFileKind { Text, Markdown, Html, Image, TooLarge, UnsupportedBinary }

public data class EnvironmentFilePayload(
    public val canonicalPath: String,
    public val mimeType: String?,
    public val kind: EnvironmentFileKind,
    public val sizeBytes: Long,
    public val textContent: String? = null,
    /** Validated raster image or font bytes, never a transport encoding. */
    public val binaryContent: ByteArray? = null,
    public val imageWidth: Int? = null,
    public val imageHeight: Int? = null,
    public val reason: String? = null,
    /** SHA-256 of the original full-file bytes in lowercase hex, when available. */
    public val contentSha256: String? = null,
    /**
     * Effective byte threshold when the reader proved the file exceeded it before transferring
     * file content; null means no such proof and must not be treated as zero transfer cost.
     */
    public val preflightLimitBytes: Long? = null,
) {
    init {
        if (preflightLimitBytes != null) {
            require(
                kind == EnvironmentFileKind.TooLarge &&
                    preflightLimitBytes > 0L &&
                    preflightLimitBytes < sizeBytes &&
                    textContent == null &&
                    binaryContent == null,
            ) {
                "preflightLimitBytes requires TooLarge with no content and 0 < preflightLimitBytes < sizeBytes."
            }
        }
    }
}

/**
 * Bundled HTML preview document and its bounded warning snapshot.
 *
 * @property warnings Up to the first 120 distinct warning details in encounter order (no omission notice).
 * @property warningsTruncated True only when at least one additional distinct warning detail was omitted.
 */
public data class HtmlPreviewBundle(
    public val srcdoc: String,
    public val warnings: List<String>,
    public val warningsTruncated: Boolean,
)
