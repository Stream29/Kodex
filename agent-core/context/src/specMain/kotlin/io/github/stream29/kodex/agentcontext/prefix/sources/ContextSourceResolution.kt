package io.github.stream29.kodex.agentcontext.prefix.sources

import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.MaxContextDocuments
import io.github.stream29.kodex.agentcontext.contract.MaxEncodedContextDocumentsBytes
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContextEstimatedTokensMeterId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.resolveContextTextBlock
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.resolveContextTextBlockOrNull

/** Default per-snapshot item count cap (`256`, matching A73 `ContextSourcesLimits.MaxItemsPerSnapshot`). */
public const val DefaultMaxInspectedContextSourceItems: Int = MaxContextDocuments

/** Default per-snapshot sanitized UTF-8 byte cap (`2 MiB`, matching A73 `ContextSourcesLimits.MaxSnapshotSanitizedBytes`). */
public const val DefaultMaxInspectedContextSourceSanitizedBytes: Long = MaxEncodedContextDocumentsBytes.toLong()

/** One environment-qualified custom context root retaining its 0-based global settings index. */
public data class IndexedContextCustomRoot(
    public val globalIndex: Int,
    public val root: AgentCwd,
) {
    init {
        require(globalIndex >= 0) {
            "IndexedContextCustomRoot.globalIndex must be non-negative: $globalIndex."
        }
    }
}

/** Ordered custom context roots hosted on one non-workspace remote environment. */
public data class RemoteContextRootGroup(
    public val environmentId: String,
    public val roots: List<IndexedContextCustomRoot>,
) {
    init {
        require(environmentId.isNotBlank()) {
            "RemoteContextRootGroup.environmentId must not be blank."
        }
        require(roots.isNotEmpty()) {
            "RemoteContextRootGroup.roots must not be empty."
        }
        for (entry in roots) {
            require(entry.root.environmentId == environmentId) {
                "RemoteContextRootGroup root environment '${entry.root.environmentId}' does not match '$environmentId'."
            }
        }
    }

    /** Custom source request entries aligned with global settings order. */
    public val customSources: List<AgentContextCustomSource>
        get() = roots.map { AgentContextCustomSource(it.root.path) }

    /** Post-merge 0-based global custom-root indices aligned with [customSources]. */
    public val customRootIndices: List<Int>
        get() = roots.map { it.globalIndex }
}

/**
 * Custom context roots partitioned into workspace-local roots and distinct remote environment
 * groups, preserving first-seen remote environment order and global 0-based indices.
 */
public data class GroupedContextTargets(
    public val workspaceCustomRoots: List<IndexedContextCustomRoot>,
    public val remoteGroups: List<RemoteContextRootGroup>,
)

/**
 * Concrete built-in workspace scan inputs derived from [AgentContextSourceSettings] and ordered
 * environment-qualified custom roots, preserving legacy bare `baseSources.customSources` behavior.
 */
public data class BuiltInContextScanPlan(
    public val workspaceEnvironmentId: String,
    public val workspaceSources: AgentContextSourceSettings,
    public val workspaceCustomRootIndices: List<Int>,
    public val remoteGroups: List<RemoteContextRootGroup>,
) {
    init {
        require(workspaceEnvironmentId.isNotBlank()) {
            "BuiltInContextScanPlan.workspaceEnvironmentId must not be blank."
        }
    }

    /** Total authorized environments to scan (`1` workspace + each distinct remote group). */
    public val expectedTargetCount: Int
        get() = 1 + remoteGroups.size

    /** Distinct environments participating in this built-in scan (workspace first, then remotes). */
    public val participatingEnvironmentIds: List<String>
        get() = buildList(1 + remoteGroups.size) {
            add(workspaceEnvironmentId)
            for (group in remoteGroups) add(group.environmentId)
        }
}

/**
 * Accepted built-in context documents after canonical ordering, 32 KiB cumulative UTF-8 project
 * instruction budgeting, and skill frontmatter parsing / scope-precedence deduplication.
 *
 * Shared by model prefix construction (`AgentContextPrefixResolver`) and personal A73 inspection
 * (`inspectBuiltInContextSources`) so both observe the exact same accepted instructions, skills,
 * ordering, and project budget truncation signal.
 */
public data class ResolvedBuiltInContextDocuments(
    public val instructions: List<AgentsMdInstruction>,
    public val availableSkills: List<AvailableSkill>,
    public val projectBudgetTruncated: Boolean,
)

/** One accepted remote custom-root instruction document for ACP, retaining structured origin metadata. */
public data class ResolvedAcpRemoteInstruction(
    public val source: String,
    public val text: String,
    public val path: String,
    public val environmentId: String? = null,
    public val environmentName: String? = null,
    public val customRootIndex: Int? = null,
) {
    init {
        require(customRootIndex == null || customRootIndex >= 0) {
            "ResolvedAcpRemoteInstruction.customRootIndex must be non-negative when present."
        }
    }
}

/** One accepted deduplicated remote custom-root skill for ACP, retaining structured origin metadata. */
public data class ResolvedAcpRemoteSkill(
    public val name: String,
    public val description: String,
    public val source: String,
    public val path: String,
    public val environmentId: String? = null,
    public val environmentName: String? = null,
    public val customRootIndex: Int? = null,
) {
    init {
        require(customRootIndex == null || customRootIndex >= 0) {
            "ResolvedAcpRemoteSkill.customRootIndex must be non-negative when present."
        }
    }
}

/**
 * Accepted remote custom-root instructions and skills for ACP in canonical delivery order
 * (remote instructions first, then deduplicated sorted remote skills).
 */
public data class ResolvedAcpRemoteContextDocuments(
    public val instructions: List<ResolvedAcpRemoteInstruction>,
    public val skills: List<ResolvedAcpRemoteSkill>,
)

/** Safe item category aligned 1:1 with A73 `ContextSourceKind`. */
public enum class InspectedContextSourceKind {
    Skill,
    AgentsMd,
}

/** Coverage classification aligned 1:1 with A73 `ContextSourcesCoverage`. */
public enum class InspectedContextSourcesCoverage {
    Complete,
    Partial,
    Unavailable,
}

/** Closed safe issue markers aligned 1:1 with A73 `ContextSourcesIssue` (no paths, names, or IDs). */
public enum class InspectedContextSourcesIssue {
    WorkingDirectoryMissing,
    EnvironmentOffline,
    ScanTruncated,
    OptionalSourceFailed,
    MergeTailDropped,
    ProjectBudgetTruncated,
    SnapshotLimitReached,
}

/**
 * Scan-phase outcomes reported by the caller after authorized device scans and bounded merges.
 *
 * Performs no scanning itself; enforces that unread targets carry an explicit unreadability issue.
 */
public data class ContextSourceScanOutcome(
    public val expectedTargetCount: Int,
    public val readableTargetCount: Int,
    public val workingDirectoryMissing: Boolean = false,
    public val environmentOffline: Boolean = false,
    public val scanTruncated: Boolean = false,
    public val optionalSourceFailed: Boolean = false,
    public val mergeTailDropped: Boolean = false,
) {
    init {
        require(expectedTargetCount >= 0) {
            "ContextSourceScanOutcome.expectedTargetCount must be non-negative: $expectedTargetCount."
        }
        require(readableTargetCount in 0..expectedTargetCount) {
            "ContextSourceScanOutcome.readableTargetCount ($readableTargetCount) must be in 0..$expectedTargetCount."
        }
        require(readableTargetCount == expectedTargetCount || environmentOffline || optionalSourceFailed) {
            "Unread context scan targets ($readableTargetCount/$expectedTargetCount) require environmentOffline or optionalSourceFailed."
        }
    }
}

/**
 * One sanitized, measured workspace source entry for A73 temporary snapshots.
 *
 * - [sanitizedText] is sanitized once via the caller-supplied canonical sanitizer
 *   (`sanitizeContextInspectionText`) before UTF-8 measurement and snapshot tail-clipping.
 * - [sourceEnvironmentId] is kept solely for server-side per-item re-authorization on A73 `read`;
 *   it is never embedded in [sanitizedText], never exposed in manifests, and never printed by [toString].
 */
public data class InspectedContextSourceItem(
    public val index: Int,
    public val kind: InspectedContextSourceKind,
    public val estimatedTokens: Long,
    public val sanitizedUtf8Bytes: Long,
    public val sanitizedText: String,
    public val sourceEnvironmentId: String? = null,
) {
    init {
        require(index >= 0) {
            "InspectedContextSourceItem.index must be non-negative: $index."
        }
        require(estimatedTokens >= 0L) {
            "InspectedContextSourceItem.estimatedTokens must be non-negative: $estimatedTokens."
        }
        require(sanitizedUtf8Bytes >= 0L) {
            "InspectedContextSourceItem.sanitizedUtf8Bytes must be non-negative: $sanitizedUtf8Bytes."
        }
    }

    /**
     * Resolves progressive UTF-16 block [block] (`4095` first block, `32767` subsequent blocks,
     * surrogate-pair adjusted; explicit `null` selects the last block, `0` for empty text) and
     * constructs the caller's target body (for example `ContextTextBody::Content`).
     *
     * Returns `null` when [block] is negative or out of bounds.
     */
    public inline fun <R> readTextBlockOrNull(
        block: Int?,
        build: (block: Int, start: Int, total: Int, text: String) -> R,
    ): R? {
        val range = resolveContextTextBlockOrNull(sanitizedText, block) ?: return null
        return build(
            range.block,
            range.start,
            range.total,
            sanitizedText.substring(range.start, range.endExclusive),
        )
    }

    /**
     * Resolves progressive UTF-16 block [block] via `resolveContextTextBlock` and constructs the
     * caller's target body (for example `ContextTextBody::Content`), throwing
     * [IllegalArgumentException] when [block] is negative or out of bounds.
     */
    public inline fun <R> readTextBlock(
        block: Int?,
        build: (block: Int, start: Int, total: Int, text: String) -> R,
    ): R {
        val range = resolveContextTextBlock(sanitizedText, block)
        return build(
            range.block,
            range.start,
            range.total,
            sanitizedText.substring(range.start, range.endExclusive),
        )
    }

    override fun toString(): String =
        "InspectedContextSourceItem(index=$index, kind=$kind, estimatedTokens=$estimatedTokens, " +
            "sanitizedUtf8Bytes=$sanitizedUtf8Bytes, textLength=${sanitizedText.length})"
}

/**
 * Pure personal-inspection projection of currently scanned workspace sources.
 *
 * Satisfies all A73 `Manifest` structural invariants by construction (`meterId`, contiguous 0-based
 * `items`, deduplicated `issues`, coverage-vs-issues consistency, and `totalSanitizedUtf8Bytes`).
 * Represents only current workspace sources, never historical model input.
 */
public data class InspectedContextSources(
    public val meterId: String = ContextEstimatedTokensMeterId,
    public val coverage: InspectedContextSourcesCoverage,
    public val issues: List<InspectedContextSourcesIssue>,
    public val items: List<InspectedContextSourceItem>,
    public val totalSanitizedUtf8Bytes: Long,
    public val projectBudgetTruncated: Boolean,
    public val snapshotLimitReached: Boolean,
) {
    init {
        require(meterId == ContextEstimatedTokensMeterId) {
            "Unsupported context sources meterId: $meterId."
        }
        require(totalSanitizedUtf8Bytes >= 0L) {
            "totalSanitizedUtf8Bytes must be non-negative: $totalSanitizedUtf8Bytes."
        }
        for (position in items.indices) {
            require(items[position].index == position) {
                "InspectedContextSources items must use contiguous 0-based indices (expected $position, got ${items[position].index})."
            }
        }
        require(issues.distinct().size == issues.size) {
            "InspectedContextSources issues must not contain duplicates."
        }
        when (coverage) {
            InspectedContextSourcesCoverage.Complete -> require(issues.isEmpty()) {
                "Complete coverage must not report issues."
            }
            InspectedContextSourcesCoverage.Partial -> require(issues.isNotEmpty()) {
                "Partial coverage requires at least one issue."
            }
            InspectedContextSourcesCoverage.Unavailable -> {
                require(items.isEmpty()) { "Unavailable coverage must not carry items." }
                require(issues.isNotEmpty()) { "Unavailable coverage requires at least one issue." }
            }
        }
    }
}

/** Groups [customRoots] into workspace-local custom roots and distinct remote environment groups. */
public expect fun groupContextTargets(
    cwdEnvironmentId: String,
    customRoots: List<AgentCwd>,
): GroupedContextTargets

/**
 * Builds the exact built-in scan inputs (workspace custom roots + remote custom-root groups)
 * shared by runtime prefix resolution and A73 personal inspection.
 */
public expect fun planBuiltInContextScan(
    baseSources: AgentContextSourceSettings,
    cwdEnvironmentId: String,
    customRoots: List<AgentCwd>,
): BuiltInContextScanPlan

/**
 * Pure built-in document resolver shared by model prefix construction and personal inspection.
 *
 * Orders [documents] canonically, keeps non-blank user instructions without budget limit, applies
 * the 32 KiB cumulative UTF-8 `ProjectInstructionBudget` to project instructions, parses and
 * deduplicates skills (project beats user; later wins within each scope), and sorts skills by
 * `(scope.rank, name, path)`. Performs no I/O or scanning.
 */
public expect fun resolveBuiltInContextDocuments(
    documents: List<RemoteContextDocument>,
): ResolvedBuiltInContextDocuments

/**
 * Pure ACP remote custom-root document resolver shared by runtime `AcpRemoteSnapshot` construction
 * and personal inspection.
 *
 * Orders [documents] canonically, keeps non-blank instructions in order, parses skill frontmatter
 * (preserving cross-platform `/` and `\` parent-directory fallback), deduplicates skills by name
 * (last wins in canonical order), and sorts skills by `(name, source)`.
 *
 * When [cwdEnvironmentId] is non-null, retains only provable remote custom-root documents
 * (`scope == "user"`, non-null `customRootIndex`, non-blank `environmentId != cwdEnvironmentId`).
 * Performs no I/O or scanning.
 */
public expect fun resolveAcpRemoteContextDocuments(
    documents: List<RemoteContextDocument>,
    cwdEnvironmentId: String? = null,
): ResolvedAcpRemoteContextDocuments

/**
 * Projects already-scanned built-in workspace [documents] into A73 personal-inspection items,
 * coverage, and issues.
 *
 * Reuses [resolveBuiltInContextDocuments], emits skills before AGENTS.md instructions (matching
 * `renderBuiltIn`), formats each allowlisted item with LF-separated fields (never leaking
 * `environmentId`), applies [sanitize] (callers must pass `sanitizeContextInspectionText`) once
 * per item, measures via `ContextTextMeasurement`, and tail-clips at [maxItems] and
 * [maxSanitizedBytes] without backfilling.
 */
public expect fun inspectBuiltInContextSources(
    documents: List<RemoteContextDocument>,
    scanOutcome: ContextSourceScanOutcome,
    sanitize: (String) -> String,
    maxItems: Int = DefaultMaxInspectedContextSourceItems,
    maxSanitizedBytes: Long = DefaultMaxInspectedContextSourceSanitizedBytes,
): InspectedContextSources

/**
 * Projects already-scanned ACP remote custom-root [documents] into A73 personal-inspection items,
 * coverage, and issues.
 *
 * Retains only provable remote custom roots (`scope == "user"`, non-null `customRootIndex`,
 * non-blank `environmentId != cwdEnvironmentId`), reuses [resolveAcpRemoteContextDocuments], emits
 * remote instructions before remote skills (matching `AcpRemoteSnapshot`), formats each allowlisted
 * item with LF-separated fields (never leaking `environmentId`), applies [sanitize] (callers must
 * pass `sanitizeContextInspectionText`) once per item, measures via `ContextTextMeasurement`, and
 * tail-clips at [maxItems] and [maxSanitizedBytes] without backfilling.
 */
public expect fun inspectAcpContextSources(
    cwdEnvironmentId: String,
    documents: List<RemoteContextDocument>,
    scanOutcome: ContextSourceScanOutcome,
    sanitize: (String) -> String,
    maxItems: Int = DefaultMaxInspectedContextSourceItems,
    maxSanitizedBytes: Long = DefaultMaxInspectedContextSourceSanitizedBytes,
): InspectedContextSources
