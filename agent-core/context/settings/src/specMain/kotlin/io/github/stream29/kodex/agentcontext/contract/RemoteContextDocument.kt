package io.github.stream29.kodex.agentcontext.contract

import kotlinx.serialization.Serializable

/** Maximum number of context documents retained in one bounded merged prefix. */
public const val MaxContextDocuments: Int = 256

/** Maximum compact UTF-8 JSON array byte length retained in one bounded merged prefix. */
public const val MaxEncodedContextDocumentsBytes: Int = 2 * 1024 * 1024

/**
 * Context document (`AGENTS.md`, `AGENTS.override.md`, or `SKILL.md`) fetched from a bound remote
 * execution environment instead of the local host filesystem.
 *
 * @property path Logical path on the source environment, never prefixed with an environment name.
 * @property scope Discovery scope (`"user"` or `"project"`).
 * @property kind Document kind (`"agents_md"`, `"agents_override_md"`, or `"skill"`).
 * @property content UTF-8 document text.
 * @property environmentId Stable source environment ID, or `null` when omitted by legacy or unattributed callers.
 * @property environmentName Source environment display label resolved for display, or `null` when omitted or unavailable.
 * @property customRootIndex Post-merge 0-based global index into the ordered custom roots list (not a device-reported request-local index); `null` for built-in user roots, project files, and legacy unattributed documents.
 * @throws IllegalArgumentException if [customRootIndex] is negative or attached to a non-`"user"` [scope].
 */
@Serializable
public data class RemoteContextDocument(
    public val path: String,
    public val scope: String,
    public val kind: String,
    public val content: String,
    public val environmentId: String? = null,
    public val environmentName: String? = null,
    public val customRootIndex: Int? = null,
) {
    init {
        require(customRootIndex == null || customRootIndex >= 0) {
            "RemoteContextDocument.customRootIndex must be non-negative when present."
        }
        require(customRootIndex == null || scope == "user") {
            "Only user-scoped context documents may carry customRootIndex."
        }
    }
}

/** Bounded canonical merge result distinguishing complete merges from tail-clipped ones. */
public data class MergedContextDocuments(
    public val documents: List<RemoteContextDocument>,
    public val tailDropped: Boolean,
)

/**
 * Orders [documents] into the canonical context-document order without applying merge bounds.
 *
 * Instructions precede skills. Instructions order built-in user roots, custom user roots by
 * ascending global [RemoteContextDocument.customRootIndex], then project roots. Skills order
 * built-in user roots, custom user roots by ascending [RemoteContextDocument.customRootIndex] and
 * logical [RemoteContextDocument.path], then project roots. Unknown kinds follow skills; ties
 * preserve original input order.
 */
public expect fun orderContextDocuments(
    documents: List<RemoteContextDocument>,
): List<RemoteContextDocument>

/**
 * Merges [current] and [incoming] into one bounded, canonically ordered prefix.
 *
 * Ordering puts instructions before skills. Instructions order built-in user roots, custom user
 * roots by ascending global [RemoteContextDocument.customRootIndex], then project roots. Skills
 * order built-in user roots, custom user roots by ascending [RemoteContextDocument.customRootIndex]
 * and logical [RemoteContextDocument.path], then project roots. Non-custom groups retain their
 * existing order with [current] before [incoming]. Unknown kinds follow skills in original order.
 *
 * The merged result is always tail-truncated to at most [MaxContextDocuments] entries and at most
 * [MaxEncodedContextDocumentsBytes] bytes when encoded as a compact JSON array (including when one
 * input list is empty), without backfilling smaller entries behind the first entry that does not
 * fit. Callers should treat `result.size < current.size + incoming.size` as an incomplete merge.
 */
public expect fun mergeContextDocuments(
    current: List<RemoteContextDocument>,
    incoming: List<RemoteContextDocument>,
): List<RemoteContextDocument>

/**
 * Merges [current] and [incoming] under the exact same canonical ordering and tail-truncation
 * bounds as [mergeContextDocuments], explicitly returning [MergedContextDocuments.tailDropped].
 */
public expect fun mergeContextDocumentsWithStatus(
    current: List<RemoteContextDocument>,
    incoming: List<RemoteContextDocument>,
): MergedContextDocuments
