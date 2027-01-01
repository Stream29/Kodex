package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContextEstimatedTokensMeterId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContextTextContinuationBlockNominalLength
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContextTextFirstBlockNominalLength
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.contextTextLastBlockIndex
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.contextTextNominalBoundary
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Protocol constants shared by A68 Context Inspection (`context_axis`, `context_hover`)
 * and sibling context-inspection readers (including A73 current-source reads).
 */
public object ContextInspectionContract {
    /** Canonical lightweight clean-item estimation identifier (`ceil(3 * utf8Bytes / 10)`). */
    public const val MeterId: String = ContextEstimatedTokensMeterId

    /** Maximum displayable history items in one complete axis directory or one append payload. */
    public const val MaxHistoryItems: Int = 8_192

    /** Maximum raw commit parts fetched per storage batch during axis projection. */
    public const val RawPartBatchSize: Int = 64

    /** Nominal UTF-16 length of progressive text block `0` (`[0, min(total, 4095))`). */
    public const val FirstHoverBlockStride: Int = ContextTextFirstBlockNominalLength

    /** Nominal UTF-16 stride of each subsequent progressive text block `k >= 1`. */
    public const val NextHoverBlockStride: Int = ContextTextContinuationBlockNominalLength
}

/**
 * Closed runner kind shared across saved-prefix inspection and current-source snapshot matching.
 *
 * Serializes to the exact [AgentRunnerSettings.wireKind] discriminator (`"responses"`,
 * `"gemini_interactions"`, `"acp"`).
 */
@Serializable
public enum class ContextRunnerKind(public val wireKind: String) {
    @SerialName("responses") Responses("responses"),
    @SerialName("gemini_interactions") GeminiInteractions("gemini_interactions"),
    @SerialName("acp") Acp("acp");

    public companion object {
        public fun from(runner: AgentRunnerSettings): ContextRunnerKind = when (runner) {
            is AgentRunnerSettings.Responses -> Responses
            is AgentRunnerSettings.Gemini -> GeminiInteractions
            is AgentRunnerSettings.Acp -> Acp
        }

        public fun fromWireKind(wireKind: String): ContextRunnerKind = when (wireKind) {
            "responses" -> Responses
            "gemini_interactions" -> GeminiInteractions
            "acp" -> Acp
            else -> throw IllegalArgumentException("Unknown context runner wireKind: $wireKind")
        }
    }
}

/**
 * Closed safe reason codes explaining why an item or field body is withheld under the
 * public-visibility boundary. Never carries raw paths, secrets, or internal diagnostics.
 */
@Serializable
public enum class ContextRestrictedReason(public val wireName: String) {
    @SerialName("encrypted_content") EncryptedContent("encrypted_content"),
    @SerialName("legacy_developer") LegacyDeveloper("legacy_developer"),
    @SerialName("native_compaction") NativeCompaction("native_compaction"),
    @SerialName("reasoning") Reasoning("reasoning"),
    @SerialName("secret_or_ambiguous_ask") SecretOrAmbiguousAsk("secret_or_ambiguous_ask"),
    @SerialName("inline_media_rejected") InlineMediaRejected("inline_media_rejected"),
    @SerialName("visibility_ineligible") VisibilityIneligible("visibility_ineligible");

    public companion object {
        private val byWireName: Map<String, ContextRestrictedReason> =
            entries.associateBy { it.wireName }

        public fun fromWireNameOrNull(wireName: String): ContextRestrictedReason? =
            byWireName[wireName]
    }
}

/** Closed non-text media categories surfaced as safe placeholders without raw URI or payload data. */
@Serializable
public enum class ContextMediaCategory {
    @SerialName("image") Image,
    @SerialName("generated_image") GeneratedImage,
    @SerialName("audio") Audio,
    @SerialName("video") Video,
    @SerialName("other") Other,
}

/**
 * Three-state field status for saved-prefix fields (`instructions`, `cwd`) and reusable
 * text-source measurements where absent, genuinely zero, and restricted are strictly distinct.
 */
@Serializable
public sealed interface ContextFieldStatus {
    /** Field is absent or not applicable (for example blank instructions or ACP runner). */
    @Serializable
    @SerialName("absent")
    public data object Absent : ContextFieldStatus

    /**
     * Eligible readable text measured under the response's `meterId`.
     * `estimatedTokens == 0L` denotes a genuine present field that sanitized to empty text.
     */
    @Serializable
    @SerialName("readable")
    public data class Readable(public val estimatedTokens: Long) : ContextFieldStatus {
        init {
            require(estimatedTokens >= 0L) {
                "Estimated tokens must be non-negative: $estimatedTokens."
            }
        }
    }

    /** Field exists but is withheld under the visibility/sanitization policy; no weight is inferred. */
    @Serializable
    @SerialName("restricted")
    public data class Restricted(public val reason: ContextRestrictedReason) : ContextFieldStatus
}

/**
 * Ordered sections of a compacted-or-uncompacted context window.
 * Enum declaration order defines the required monotonic progression:
 * `Retained < Artifact < Active < Direct`.
 */
@Serializable
public enum class ContextAxisSection {
    @SerialName("retained") Retained,
    @SerialName("artifact") Artifact,
    @SerialName("active") Active,
    @SerialName("direct") Direct,
}

/** Mutually exclusive primary source groups derived from [ContextItemKind]. */
@Serializable
public enum class ContextSourceGroup {
    @SerialName("input_event") InputEvent,
    @SerialName("model") Model,
    @SerialName("tool_call") ToolCall,
    @SerialName("tool_result") ToolResult,
    @SerialName("other_tool") OtherTool,
    @SerialName("checkpoint_artifact") CheckpointArtifact,
}

/**
 * Closed safe kind for every displayable history item on the context axis.
 * Never carries message text, tool names, commands, paths, filenames, arguments, or links.
 */
@Serializable
public enum class ContextItemKind {
    @SerialName("user_message") UserMessage,
    @SerialName("assistant_message") AssistantMessage,
    @SerialName("agent_message") AgentMessage,
    @SerialName("progress_note") ProgressNote,
    @SerialName("ask_user_event") AskUserEvent,
    @SerialName("schedule_event") ScheduleEvent,
    @SerialName("subagent_event") SubagentEvent,
    @SerialName("system_event") SystemEvent,
    @SerialName("legacy_developer_message") LegacyDeveloperMessage,
    @SerialName("reasoning") Reasoning,
    @SerialName("tool_call") ToolCall,
    @SerialName("tool_result") ToolResult,
    @SerialName("tool_intent") ToolIntent,
    @SerialName("hosted_tool") HostedTool,
    @SerialName("external_tool") ExternalTool,
    @SerialName("fallback_tool") FallbackTool,
    @SerialName("invalid_tool_call") InvalidToolCall,
    @SerialName("compaction_handoff") CompactionHandoff,
    @SerialName("compaction_summary") CompactionSummary,
    @SerialName("compaction_native") CompactionNative,
    @SerialName("unknown") Unknown;

    /** Mutually exclusive source group used for axis color and classification. */
    public val sourceGroup: ContextSourceGroup
        get() = when (this) {
            UserMessage, AgentMessage, ProgressNote, AskUserEvent, ScheduleEvent,
            SubagentEvent, SystemEvent, LegacyDeveloperMessage, Unknown -> ContextSourceGroup.InputEvent
            AssistantMessage, Reasoning -> ContextSourceGroup.Model
            ToolCall -> ContextSourceGroup.ToolCall
            ToolResult -> ContextSourceGroup.ToolResult
            ToolIntent, HostedTool, ExternalTool, FallbackTool, InvalidToolCall -> ContextSourceGroup.OtherTool
            CompactionHandoff, CompactionSummary, CompactionNative -> ContextSourceGroup.CheckpointArtifact
        }

    /** True if and only if this kind represents a [ContextAxisSection.Artifact] checkpoint artifact. */
    public val isCompactionArtifact: Boolean
        get() = this == CompactionHandoff || this == CompactionSummary || this == CompactionNative
}

/**
 * Seventh field ("weight or status") of a [ContextAxisItem].
 * Keeps genuine zero readable items (`Measured(0L)`) strictly distinct from non-readable placeholders.
 */
@Serializable
public sealed interface ContextItemMeasure {
    /** Readable sanitized item measured under the response's `meterId` (`0L` is a genuine empty text item). */
    @Serializable
    @SerialName("measured")
    public data class Measured(public val estimatedTokens: Long) : ContextItemMeasure {
        init {
            require(estimatedTokens >= 0L) {
                "Estimated tokens must be non-negative: $estimatedTokens."
            }
        }
    }

    /** Visibility-withheld item carrying only its closed safe reason; no weight is inferred. */
    @Serializable
    @SerialName("restricted")
    public data class Restricted(public val reason: ContextRestrictedReason) : ContextItemMeasure

    /** Non-text media item carrying only its closed media category; no weight or detail is sent in axis. */
    @Serializable
    @SerialName("media")
    public data class Media(public val category: ContextMediaCategory) : ContextItemMeasure

    /** Opaque unknown work item (`Work.Unknown`); no weight is inferred. */
    @Serializable
    @SerialName("unknown")
    public data object Unknown : ContextItemMeasure
}

/**
 * Unique, totally ordered real key of one projected history item within a timeline generation.
 *
 * `commitIndex` and `partIndex` identify the actual holding commit part; `section` follows
 * `Retained < Artifact < Active < Direct`; `slot` is the pre-filter slot within `Retained` or
 * `Active` (always `0` for `Artifact` and `Direct`); `part` is the 0-based candidate index
 * inside that leaf.
 */
@Serializable
public data class ContextHistoryKey(
    public val commitIndex: Long,
    public val partIndex: Int,
    public val section: ContextAxisSection,
    public val slot: Int,
    public val part: Int,
) : Comparable<ContextHistoryKey> {
    public constructor(
        position: HistoryPosition,
        section: ContextAxisSection,
        slot: Int,
        part: Int,
    ) : this(position.commitIndex, position.partIndex, section, slot, part)

    init {
        require(commitIndex > 0L && partIndex >= 0) {
            "Invalid context history position: $commitIndex:$partIndex."
        }
        require(slot >= 0) {
            "Context history slot must be non-negative: $slot."
        }
        require(part >= 0) {
            "Context history part must be non-negative: $part."
        }
        if (section == ContextAxisSection.Artifact || section == ContextAxisSection.Direct) {
            require(slot == 0) {
                "Context history slot must be 0 for section $section, got $slot."
            }
        }
    }

    public val position: HistoryPosition
        get() = HistoryPosition(commitIndex, partIndex)

    override fun compareTo(other: ContextHistoryKey): Int {
        commitIndex.compareTo(other.commitIndex).let { if (it != 0) return it }
        partIndex.compareTo(other.partIndex).let { if (it != 0) return it }
        section.compareTo(other.section).let { if (it != 0) return it }
        slot.compareTo(other.slot).let { if (it != 0) return it }
        return part.compareTo(other.part)
    }
}

/**
 * One flat seven-field entry in the ordered A68 `context_axis` directory:
 * `(commitIndex, partIndex, section, slot, part, kind, measure)`.
 *
 * Carries structural coordinates, safe kind, and weight/status only—never bodies, titles,
 * previews, commands, paths, filenames, arguments, links, or credentials.
 */
@Serializable
public data class ContextAxisItem(
    public val commitIndex: Long,
    public val partIndex: Int,
    public val section: ContextAxisSection,
    public val slot: Int,
    public val part: Int,
    public val kind: ContextItemKind,
    public val measure: ContextItemMeasure,
) {
    init {
        require(commitIndex > 0L && partIndex >= 0) {
            "Invalid context axis item position: $commitIndex:$partIndex."
        }
        require(slot >= 0) {
            "Context axis item slot must be non-negative: $slot."
        }
        require(part >= 0) {
            "Context axis item part must be non-negative: $part."
        }
        if (section == ContextAxisSection.Artifact || section == ContextAxisSection.Direct) {
            require(slot == 0) {
                "Context axis item slot must be 0 for section $section, got $slot."
            }
        }
        require((section == ContextAxisSection.Artifact) == kind.isCompactionArtifact) {
            "Artifact section requires a compaction artifact kind (section=$section, kind=$kind)."
        }
        if (kind == ContextItemKind.CompactionNative ||
            kind == ContextItemKind.Reasoning ||
            kind == ContextItemKind.LegacyDeveloperMessage
        ) {
            require(measure is ContextItemMeasure.Restricted) {
                "Kind $kind must always report ContextItemMeasure.Restricted."
            }
        }
        if (kind == ContextItemKind.Unknown) {
            require(measure == ContextItemMeasure.Unknown) {
                "Kind Unknown must always report ContextItemMeasure.Unknown."
            }
        }
    }

    public val position: HistoryPosition
        get() = HistoryPosition(commitIndex, partIndex)

    public val key: ContextHistoryKey
        get() = ContextHistoryKey(commitIndex, partIndex, section, slot, part)
}

/** Stored `CompactionPoint` kind without summary body, through coordinates, or recovery data. */
@Serializable
public enum class ContextCompactionCutKind {
    @SerialName("native") Native,
    @SerialName("summary") Summary,
    @SerialName("pruned") Pruned,
    @SerialName("repaired") Repaired,
    @SerialName("handoff") Handoff,
}

/**
 * Display-only checkpoint metadata for [ContextAxisBody.Full]: holding [position], stored [kind],
 * and [ambiguous] flag (`Partial history` when `true`). Never carries summary text, `through`
 * coordinates, encrypted content, or recovery state.
 */
@Serializable
public data class ContextCompactionCut(
    public val position: HistoryPosition,
    public val kind: ContextCompactionCutKind,
    public val ambiguous: Boolean,
)

/** Saved-setting fields eligible for A68 `context_hover` inspection under built-in runners. */
@Serializable
public enum class ContextSettingField {
    @SerialName("instructions") Instructions,
    @SerialName("cwd") Cwd,
}

/**
 * Saved settings structure at the latest `Snapshot.LlmSettings` commit through the response head.
 * Carries only [settingsPosition], [runner], and field statuses—never raw text, environment IDs,
 * historical session names, or provider credentials. Must not be persisted in client SQLite cache.
 */
@Serializable
public data class ContextSavedPrefix(
    public val settingsPosition: HistoryPosition,
    public val runner: ContextRunnerKind,
    public val instructions: ContextFieldStatus,
    public val cwd: ContextFieldStatus,
) {
    init {
        if (runner == ContextRunnerKind.Acp) {
            require(instructions == ContextFieldStatus.Absent && cwd == ContextFieldStatus.Absent) {
                "ACP savedPrefix must keep both instructions and cwd Absent."
            }
        }
    }
}

/** Discriminated payload of [AgentHistoryResult.ContextAxis]. */
@Serializable
public sealed interface ContextAxisBody {
    /** Complete ordered history directory at the response head. */
    @Serializable
    @SerialName("full")
    public data class Full(
        public val cut: ContextCompactionCut?,
        public val items: List<ContextAxisItem>,
    ) : ContextAxisBody {
        init {
            require(items.size <= ContextInspectionContract.MaxHistoryItems) {
                "ContextAxisBody.Full exceeds item limit ${ContextInspectionContract.MaxHistoryItems}: ${items.size}."
            }
            validateOrderedAxisItems(items)
            if (cut == null) {
                for (item in items) {
                    require(item.section == ContextAxisSection.Direct) {
                        "ContextAxisBody.Full without cut permits only Direct items, got ${item.section} at ${item.key}."
                    }
                }
            } else {
                for (item in items) {
                    if (item.section == ContextAxisSection.Direct) {
                        require(item.position > cut.position) {
                            "Direct item ${item.key} must strictly follow cut ${cut.position}."
                        }
                    } else {
                        require(!cut.ambiguous) {
                            "Ambiguous cut ${cut.position} must not emit non-Direct item ${item.key}."
                        }
                        require(item.position == cut.position) {
                            "Non-Direct item ${item.key} must be held at cut position ${cut.position}."
                        }
                    }
                }
            }
        }
    }

    /**
     * Incremental direct suffix strictly after [baseHead] within the same revert generation and
     * without a newer compaction cut after `baseHead.headIndex`.
     *
     * [lastCompactionIndex] is the actual latest compaction commit group at or before
     * `baseHead.headIndex` (or `null` when none exists), allowing the client to verify continuity
     * against its retained `cut?.position?.commitIndex`.
     */
    @Serializable
    @SerialName("append")
    public data class Append(
        public val baseHead: TimelineHead,
        public val lastCompactionIndex: Long?,
        public val items: List<ContextAxisItem>,
    ) : ContextAxisBody {
        init {
            require(baseHead.headIndex > 0L) {
                "ContextAxisBody.Append requires positive baseHead.headIndex, got ${baseHead.headIndex}."
            }
            require(lastCompactionIndex == null || lastCompactionIndex in 1L..baseHead.headIndex) {
                "ContextAxisBody.Append lastCompactionIndex=$lastCompactionIndex outside 1..${baseHead.headIndex}."
            }
            require(items.size <= ContextInspectionContract.MaxHistoryItems) {
                "ContextAxisBody.Append exceeds item limit ${ContextInspectionContract.MaxHistoryItems}: ${items.size}."
            }
            validateOrderedAxisItems(items)
            for (item in items) {
                require(item.section == ContextAxisSection.Direct) {
                    "ContextAxisBody.Append permits only Direct items, got ${item.section} at ${item.key}."
                }
                require(item.commitIndex > baseHead.headIndex) {
                    "ContextAxisBody.Append item ${item.key} must strictly follow baseHead.headIndex=${baseHead.headIndex}."
                }
            }
        }
    }

    /**
     * Returned when the full window or incremental suffix exceeds [limit]
     * (canonically [ContextInspectionContract.MaxHistoryItems]); no partial directory is emitted.
     */
    @Serializable
    @SerialName("too_many_items")
    public data class TooManyItems(
        public val limit: Int,
    ) : ContextAxisBody {
        init {
            require(limit > 0) {
                "ContextAxisBody.TooManyItems limit must be positive: $limit."
            }
        }
    }
}

/**
 * Target domain for A68 `context_hover`. Strictly separates history keys from saved-setting keys;
 * templates and A73 current workspace sources are never addressed through A68.
 */
@Serializable
public sealed interface ContextHoverTarget {
    @Serializable
    @SerialName("history")
    public data class History(public val key: ContextHistoryKey) : ContextHoverTarget

    @Serializable
    @SerialName("setting")
    public data class Setting(
        public val position: HistoryPosition,
        public val field: ContextSettingField,
    ) : ContextHoverTarget
}

/**
 * Hover body returned by A68 `context_hover`.
 *
 * The text-only subset [ContextTextBody] (`Content | Restricted`) is a sealed sub-interface so
 * saved-setting hover and sibling A73 `read` responses share the exact same value classes and
 * wire shapes without permitting `Media` or `Unknown` where only text or restriction is valid.
 */
@Serializable
public sealed interface ContextHoverBody {
    /**
     * Safe media placeholder. [safeDetail] carries only approved non-secret metadata (or `null`);
     * never carries raw URI payloads, base64 data, file paths, or `revisedPrompt`.
     */
    @Serializable
    @SerialName("media")
    public data class Media(
        public val category: ContextMediaCategory,
        public val safeDetail: String?,
    ) : ContextHoverBody {
        init {
            require(safeDetail == null || safeDetail.isNotBlank()) {
                "ContextHoverBody.Media safeDetail must be null or non-blank."
            }
        }
    }

    /** Safe placeholder for opaque `Work.Unknown` items. */
    @Serializable
    @SerialName("unknown")
    public data object Unknown : ContextHoverBody
}

/**
 * Shared readable-or-restricted body used by A68 history hover, A68 saved-setting hover, and
 * A73 current-source `read` responses.
 */
@Serializable
public sealed interface ContextTextBody : ContextHoverBody {
    /**
     * One progressive UTF-16 block of sanitized text:
     * - `b(0) = 0`, `b(k) = min(total, 4095 + (k - 1) * 32767)` for `k >= 1`
     * - internal boundaries step left by 1 UTF-16 code unit when splitting a valid surrogate pair
     * - empty text (`total == 0`) permits only `block == 0`, `start == 0`, `text == ""`
     *
     * [start] and [total] are UTF-16 code-unit positions, never token estimates.
     */
    @Serializable
    @SerialName("content")
    public data class Content(
        public val block: Int,
        public val start: Int,
        public val total: Int,
        public val text: String,
    ) : ContextTextBody {
        public val lastBlock: Int
            get() = contextTextLastBlockIndex(total)

        public val end: Int
            get() = start + text.length

        public val hasPrevious: Boolean
            get() = block > 0

        public val hasNext: Boolean
            get() = block < lastBlock

        init {
            require(total >= 0) { "ContextTextBody.Content total must be non-negative: $total." }
            val maxBlock = contextTextLastBlockIndex(total)
            require(block in 0..maxBlock) {
                "ContextTextBody.Content block=$block outside valid range 0..$maxBlock for total=$total."
            }
            val startNominal = contextTextNominalBoundary(total, block.toLong())
            val endNominal = contextTextNominalBoundary(total, block.toLong() + 1L)
            val minStart = if (startNominal > 0 && startNominal < total) startNominal - 1 else startNominal
            val minEnd = if (endNominal > 0 && endNominal < total) endNominal - 1 else endNominal
            require(start in minStart..startNominal) {
                "ContextTextBody.Content start=$start incompatible with block=$block (expected $minStart..$startNominal)."
            }
            val actualEnd = start.toLong() + text.length.toLong()
            require(actualEnd in minEnd.toLong()..endNominal.toLong()) {
                "ContextTextBody.Content end=$actualEnd incompatible with block=$block (expected $minEnd..$endNominal)."
            }
        }

        override fun toString(): String =
            "Content(block=$block, start=$start, total=$total, textLength=${text.length})"
    }

    /** Body withheld under visibility or sanitization policy, carrying only its closed safe reason. */
    @Serializable
    @SerialName("restricted")
    public data class Restricted(
        public val reason: ContextRestrictedReason,
    ) : ContextTextBody
}

/**
 * Reliable rendering format hint for a [ContextItemKind.ToolCall] history hover payload.
 *
 * Populated strictly from structured commit types (`StableSpawnTerminal` -> [Script],
 * `StablePatch` -> [Patch]) and omitted for all other items.
 */
@Serializable
public enum class ContextToolCallFormat {
    @SerialName("script")
    Script,

    @SerialName("patch")
    Patch,
}

/** Resolved item returned by [AgentHistoryResult.ContextHover]. */
@Serializable
public sealed interface ContextHoverFound {
    public val target: ContextHoverTarget
    public val body: ContextHoverBody

    @Serializable
    @SerialName("history")
    public data class History(
        public val key: ContextHistoryKey,
        public val kind: ContextItemKind,
        override val body: ContextHoverBody,
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        public val toolCallFormat: ContextToolCallFormat? = null,
    ) : ContextHoverFound {
        override val target: ContextHoverTarget.History
            get() = ContextHoverTarget.History(key)

        init {
            require((key.section == ContextAxisSection.Artifact) == kind.isCompactionArtifact) {
                "Artifact section requires a compaction artifact kind (section=${key.section}, kind=$kind)."
            }
            if (kind == ContextItemKind.CompactionNative ||
                kind == ContextItemKind.Reasoning ||
                kind == ContextItemKind.LegacyDeveloperMessage
            ) {
                require(body is ContextTextBody.Restricted) {
                    "Kind $kind must always return ContextTextBody.Restricted."
                }
            }
            if (kind == ContextItemKind.Unknown) {
                require(body == ContextHoverBody.Unknown) {
                    "Kind Unknown must always return ContextHoverBody.Unknown."
                }
            }
            require(toolCallFormat == null || (kind == ContextItemKind.ToolCall && body is ContextTextBody.Content)) {
                "ContextHoverFound.History toolCallFormat=$toolCallFormat is only valid for ToolCall with ContextTextBody.Content."
            }
        }
    }

    @Serializable
    @SerialName("setting")
    public data class Setting(
        public val position: HistoryPosition,
        public val field: ContextSettingField,
        override val body: ContextTextBody,
    ) : ContextHoverFound {
        override val target: ContextHoverTarget.Setting
            get() = ContextHoverTarget.Setting(position, this.field)
    }
}

private fun validateOrderedAxisItems(items: List<ContextAxisItem>) {
    var previous: ContextAxisItem? = null
    for (item in items) {
        if (previous != null) {
            require(previous.section <= item.section) {
                "Context axis sections must be monotonically non-decreasing: ${previous.section} then ${item.section}."
            }
            require(previous.key < item.key) {
                "Context axis items must be strictly ordered with unique keys: ${previous.key} then ${item.key}."
            }
        }
        previous = item
    }
}
