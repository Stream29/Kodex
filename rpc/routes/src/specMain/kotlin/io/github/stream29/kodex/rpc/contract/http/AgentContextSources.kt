package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.contract.ContextInspectionContract
import io.github.stream29.kodex.agentstorage.contract.ContextRestrictedReason
import io.github.stream29.kodex.agentstorage.contract.ContextRunnerKind
import io.github.stream29.kodex.agentstorage.contract.ContextTextBody
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.isBusinessOpaqueReference
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Approved bounds for A73 personal on-demand workspace context source reads.
 *
 * Snapshots are instance-local, temporary, and non-renewing; they are never persisted to PG,
 * Redis, logs, or client SQLite caches.
 */
public object ContextSourcesLimits {
    public const val MeterId: String = ContextInspectionContract.MeterId
    public val SnapshotTtl: Duration = 5.minutes
    public const val MaxItemsPerSnapshot: Int = 256
    public const val MaxSnapshotSanitizedBytes: Long = 2L * 1024L * 1024L
    public const val MaxSnapshotsPerInstance: Int = 256
    public const val MaxInstanceTotalBytes: Long = 32L * 1024L * 1024L
}

/**
 * Opaque 128-bit random handle for one per-(tenant, caller, agent) temporary A73 snapshot.
 * Never grants or substitutes for live authorization on subsequent reads.
 */
@JvmInline
@Serializable
public value class ContextSourcesSnapshotId(public val value: String) {
    init {
        require(isBusinessOpaqueReference(value)) { "Invalid context sources snapshot reference." }
    }

    override fun toString(): String = "ContextSourcesSnapshotId(<opaque>)"
}

/** Strict request union for `A73 POST /api/agents/{agentId}/context-sources`. */
@Serializable
public sealed interface ContextSourcesQuery {
    /**
     * Authorizes and scans currently accessible workspace context sources at [expectedRevertClock],
     * replacing any prior snapshot held for this `(tenant, caller, agent)` on the current API instance.
     */
    @Serializable
    @SerialName("scan_current")
    public data class ScanCurrent(
        public val expectedRevertClock: RevertClock,
    ) : ContextSourcesQuery

    /**
     * Reads one progressive UTF-16 text block (or restricted explanation) for item [index] in
     * [snapshotId].
     *
     * [block] is required on the wire with no default value: nonnegative integer selects that 0-based
     * block, and explicit JSON `null` requests the last block (`0` for empty text or restricted items).
     * Every read independently re-verifies subject, operator/personal+history/file permissions,
     * revert clock, cwd/runner, and source ownership rather than trusting [snapshotId].
     */
    @Serializable
    @SerialName("read")
    public data class Read(
        public val snapshotId: ContextSourcesSnapshotId,
        public val index: Int,
        public val block: Int?,
    ) : ContextSourcesQuery {
        init {
            require(index in 0 until ContextSourcesLimits.MaxItemsPerSnapshot) {
                "Context source index out of range: $index."
            }
            require(block == null || block >= 0) {
                "Context source block index must be nonnegative or null: $block."
            }
        }
    }
}

/** Safe item category disclosed in A73 manifest directories without paths, names, or text. */
@Serializable
public enum class ContextSourceKind {
    @SerialName("skill")
    Skill,

    @SerialName("agents_md")
    AgentsMd,
}

/**
 * Actual scan coverage reported by A73.
 *
 * Missing working directory, offline authorized device, device truncation, optional source failure,
 * merge tail drop, project budget clipping, or snapshot limits yield [Partial]; total unreadability
 * yields [Unavailable], distinct from a [Complete] empty set.
 */
@Serializable
public enum class ContextSourcesCoverage {
    @SerialName("complete")
    Complete,

    @SerialName("partial")
    Partial,

    @SerialName("unavailable")
    Unavailable,
}

/**
 * Closed safe issue markers explaining non-complete [ContextSourcesCoverage].
 * Never carries file paths, names, environment IDs, display names, or raw diagnostic text.
 */
@Serializable
public enum class ContextSourcesIssue {
    @SerialName("working_directory_missing")
    WorkingDirectoryMissing,

    @SerialName("environment_offline")
    EnvironmentOffline,

    @SerialName("scan_truncated")
    ScanTruncated,

    @SerialName("optional_source_failed")
    OptionalSourceFailed,

    @SerialName("merge_tail_dropped")
    MergeTailDropped,

    @SerialName("project_budget_truncated")
    ProjectBudgetTruncated,

    @SerialName("snapshot_limit_reached")
    SnapshotLimitReached,
}

/**
 * Per-item measurement status inside [ContextSourceItem].
 *
 * Reuses [ContextRestrictedReason] from A68 without duplicating A68 history-only states
 * (`Media`, `Unknown`) or saved-prefix `Absent`.
 */
@Serializable
public sealed interface ContextSourceMetric {
    /** Estimated tokens under [ContextInspectionContract.MeterId]; empty sanitized text is exact `0L`. */
    @Serializable
    @SerialName("measured")
    public data class Measured(
        public val estimatedTokens: Long,
    ) : ContextSourceMetric {
        init {
            require(estimatedTokens >= 0L) {
                "Measured context source estimatedTokens must be nonnegative: $estimatedTokens."
            }
        }
    }

    /** Restricted source item; never discloses or infers text length or weight. */
    @Serializable
    @SerialName("restricted")
    public data class Restricted(
        public val reason: ContextRestrictedReason,
    ) : ContextSourceMetric
}

/**
 * One ordered manifest entry for A73.
 * Discloses only 0-based [index], safe [kind], and [metric]; never carries paths, filenames,
 * skill names/descriptions, environment IDs, display names, previews, or content.
 */
@Serializable
public data class ContextSourceItem(
    public val index: Int,
    public val kind: ContextSourceKind,
    public val metric: ContextSourceMetric,
) {
    init {
        require(index in 0 until ContextSourcesLimits.MaxItemsPerSnapshot) {
            "Context source item index out of range: $index."
        }
    }
}

/** Strict response union for `A73 POST /api/agents/{agentId}/context-sources`. */
@Serializable
public sealed interface ContextSourcesResult {
    /**
     * Directory manifest produced by [ContextSourcesQuery.ScanCurrent].
     *
     * [observedHead] is independent of any fixed A68 inspection head; [settingsPosition] and
     * [runner] ([ContextRunnerKind], shared with A68 `ContextSavedPrefix`) bind merge compatibility
     * on the client. [items] contains no paths, names, or text content.
     */
    @Serializable
    @SerialName("manifest")
    public data class Manifest(
        public val snapshotId: ContextSourcesSnapshotId,
        public val observedHead: TimelineHead,
        public val settingsPosition: HistoryPosition,
        public val runner: ContextRunnerKind,
        public val readAt: Instant,
        public val expiresAt: Instant,
        public val coverage: ContextSourcesCoverage,
        public val issues: List<ContextSourcesIssue>,
        public val meterId: String,
        public val items: List<ContextSourceItem>,
    ) : ContextSourcesResult {
        init {
            require(observedHead.headIndex > 0L) {
                "Observed head must be initialized (headIndex > 0): $observedHead."
            }
            require(settingsPosition.commitIndex in 1L..observedHead.headIndex) {
                "Settings position $settingsPosition exceeds observed head ${observedHead.headIndex}."
            }
            require(expiresAt > readAt) {
                "Snapshot expiresAt ($expiresAt) must be strictly after readAt ($readAt)."
            }
            require(expiresAt - readAt <= ContextSourcesLimits.SnapshotTtl) {
                "Snapshot TTL (${expiresAt - readAt}) exceeds limit ${ContextSourcesLimits.SnapshotTtl}."
            }
            require(meterId == ContextSourcesLimits.MeterId) {
                "Unsupported context sources meterId: $meterId."
            }
            require(items.size <= ContextSourcesLimits.MaxItemsPerSnapshot) {
                "Manifest item count ${items.size} exceeds limit ${ContextSourcesLimits.MaxItemsPerSnapshot}."
            }
            for (position in items.indices) {
                require(items[position].index == position) {
                    "Manifest items must use contiguous 0-based indices (expected $position, got ${items[position].index})."
                }
            }
            require(issues.distinct().size == issues.size) {
                "Manifest issues must not contain duplicates."
            }
            when (coverage) {
                ContextSourcesCoverage.Complete -> require(issues.isEmpty()) {
                    "Complete coverage must not report issues."
                }
                ContextSourcesCoverage.Partial -> require(issues.isNotEmpty()) {
                    "Partial coverage requires at least one issue."
                }
                ContextSourcesCoverage.Unavailable -> {
                    require(items.isEmpty()) { "Unavailable coverage must not carry manifest items." }
                    require(issues.isNotEmpty()) { "Unavailable coverage requires at least one issue." }
                }
            }
        }
    }

    /**
     * Single-item hover payload produced by [ContextSourcesQuery.Read].
     * Reuses [ContextTextBody] (`Content | Restricted`) shared with A68 hover reads.
     */
    @Serializable
    @SerialName("item")
    public data class Item(
        public val snapshotId: ContextSourcesSnapshotId,
        public val index: Int,
        public val body: ContextTextBody,
    ) : ContextSourcesResult {
        init {
            require(index in 0 until ContextSourcesLimits.MaxItemsPerSnapshot) {
                "Context source item index out of range: $index."
            }
        }

        override fun toString(): String {
            val safeBody = when (body) {
                is ContextTextBody.Content ->
                    "Content(block=${body.block}, start=${body.start}, total=${body.total}, textLength=${body.text.length})"
                is ContextTextBody.Restricted -> body.toString()
            }
            return "Item(snapshotId=$snapshotId, index=$index, body=$safeBody)"
        }
    }

    /**
     * Referenced snapshot is expired, replaced, evicted, or absent on this API instance.
     * Clients must prompt a manual re-scan via [ContextSourcesQuery.ScanCurrent].
     */
    @Serializable
    @SerialName("snapshot_unavailable")
    public data object SnapshotUnavailable : ContextSourcesResult

    /**
     * Authorized source environment or binding is unavailable and cannot currently be read.
     * Distinct from authorization refusal (`FORBIDDEN`) and from a [ContextSourcesCoverage.Complete] empty set.
     */
    @Serializable
    @SerialName("source_unavailable")
    public data object SourceUnavailable : ContextSourcesResult
}

/**
 * Standalone A73 HTTP route declaration for personal on-demand workspace context source reads.
 *
 * Registered through [AgentBusinessRoutes.contextSources] / [AgentBusinessRoutes.all] and guarded
 * by `BusinessHttpRoute.requiresExpectedSubject`. Client adapters invoke
 * `client.unary(..., mayRetry = { false })` so A73 never auto-retries while staying a read-only
 * `QD` query without a write command nonce.
 */
public object AgentContextSourcesRoutes {
    public val contextSources: BusinessHttpRoute<BusinessParameters.Agent, ContextSourcesQuery, ContextSourcesResult> =
        BusinessOperation(
            family = BusinessFamily.Agent,
            id = "A73",
            businessMethod = AgentBusiness::contextSources.name,
            path = "/agents/{agentId}/context-sources",
            scope = BusinessScope.LiveAgent,
            errors = contextSourcesErrors,
        ).post(
            url = agentUrl,
            body = ContextSourcesQuery.serializer(),
            result = ContextSourcesResult.serializer(),
            budget = BusinessBudget.QD,
        )
}

private val contextSourcesErrors: Set<BusinessErrorCode> = setOf(
    BusinessErrorCode.AGENT_NOT_FOUND,
    BusinessErrorCode.SESSION_NOT_FOUND,
    BusinessErrorCode.AGENT_NOT_INITIALIZED,
    BusinessErrorCode.REVERT_CLOCK_MISMATCH,
    BusinessErrorCode.INVALID_REQUEST,
    BusinessErrorCode.FORBIDDEN,
    BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
    BusinessErrorCode.UNAVAILABLE,
    BusinessErrorCode.BUSY,
)
