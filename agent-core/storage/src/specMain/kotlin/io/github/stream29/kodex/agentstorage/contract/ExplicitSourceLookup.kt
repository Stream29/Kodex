package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionDetachInvalidationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason

private fun KodexAgentStorage.requireMatchingAgentId(expectedAgentId: AgentId?) {
    val storageAgentId = this.agentId
    if (expectedAgentId != null && storageAgentId != null) {
        require(expectedAgentId == storageAgentId) {
            "Requested agentId (${expectedAgentId.value}) does not match storage agentId (${storageAgentId.value})."
        }
    }
}

/**
 * Lookup outcome for a standalone explicit user `Resume` control through a frozen [TimelineHead],
 * reusing [KodexAgentStorage.findSourceRow] to preserve exact part and revert-clock boundaries.
 */
public sealed interface ExplicitResumeReceipt {
    /** Neither the role-tagged source nor the legacy delivery receipt exists through `through`. */
    public data object NotFound : ExplicitResumeReceipt

    /**
     * Confirmed committed standalone explicit `Resume` part at [row] (`row.commit == resume` with
     * `resume.reason != ResumeReason.Recovery`), matched by exact [matchedSourceEventId].
     *
     * Callers must not replay the control and should ACK using [matchedSourceEventId].
     */
    public data class Committed(
        public val row: IndexedAgentCommit,
        public val resume: Resume,
        public val matchedSourceEventId: String,
        public val isLegacyDeliveryReceipt: Boolean,
    ) : ExplicitResumeReceipt {
        init {
            require(row.commit == resume) { "Committed row commit must equal resume." }
            require(resume.reason != ResumeReason.Recovery) {
                "Committed explicit Resume receipt must not be a Recovery Resume."
            }
            require(
                if (isLegacyDeliveryReceipt) {
                    isLegacyControlDeliverySourceEventId(matchedSourceEventId)
                } else {
                    isExplicitResumeSourceEventId(matchedSourceEventId)
                },
            ) {
                "matchedSourceEventId does not match isLegacyDeliveryReceipt=$isLegacyDeliveryReceipt."
            }
        }
    }

    /**
     * A candidate source key is already occupied by a row that is not a valid standalone explicit
     * `Resume` part (e.g. a non-`Resume` part in a commit group or a `Recovery` resume).
     */
    public data class SourceConflict(
        public val row: IndexedAgentCommit,
        public val conflictingSourceEventId: String,
    ) : ExplicitResumeReceipt {
        init {
            require(
                isExplicitResumeSourceEventId(conflictingSourceEventId) ||
                    isLegacyControlDeliverySourceEventId(conflictingSourceEventId),
            ) {
                "conflictingSourceEventId must be a valid explicit Resume or legacy delivery source ID."
            }
        }
    }
}

/**
 * Reconciles a standalone explicit user `Resume` control against persisted source rows through
 * [through] using [KodexAgentStorage.findSourceRow]:
 * 1. Checks [ExplicitResumeSource.writeSourceEventId] (`resume:<deliveryId>` or
 *    `resume-command:<commandId>`), enforcing [TimelineHead.revertClock] even at `headIndex == 0`.
 * 2. When absent and [ExplicitResumeSource.legacyDeliverySourceEventId] is present, recognizes an
 *    existing pre-WD34 `control-delivery:<deliveryId>` `Resume` receipt without replaying.
 * 3. Verifies the matched source-bearing part is a non-`Recovery` [Resume], reporting
 *    [ExplicitResumeReceipt.SourceConflict] if another commit type or role occupies the key.
 */
public suspend fun KodexAgentStorage.findExplicitResumeReceipt(
    source: ExplicitResumeSource,
    through: TimelineHead,
    expectedAgentId: AgentId? = null,
): ExplicitResumeReceipt {
    requireMatchingAgentId(expectedAgentId)
    val primaryRow = findSourceRow(source.writeSourceEventId, through)
    if (primaryRow != null) {
        val resume = primaryRow.commit as? Resume
        return if (resume != null && resume.reason != ResumeReason.Recovery) {
            ExplicitResumeReceipt.Committed(
                row = primaryRow,
                resume = resume,
                matchedSourceEventId = source.writeSourceEventId,
                isLegacyDeliveryReceipt = false,
            )
        } else {
            ExplicitResumeReceipt.SourceConflict(
                row = primaryRow,
                conflictingSourceEventId = source.writeSourceEventId,
            )
        }
    }
    val legacySourceId = source.legacyDeliverySourceEventId ?: return ExplicitResumeReceipt.NotFound
    val legacyRow = findSourceRow(legacySourceId, through) ?: return ExplicitResumeReceipt.NotFound
    val legacyResume = legacyRow.commit as? Resume
    return if (legacyResume != null && legacyResume.reason != ResumeReason.Recovery) {
        ExplicitResumeReceipt.Committed(
            row = legacyRow,
            resume = legacyResume,
            matchedSourceEventId = legacySourceId,
            isLegacyDeliveryReceipt = true,
        )
    } else {
        ExplicitResumeReceipt.SourceConflict(
            row = legacyRow,
            conflictingSourceEventId = legacySourceId,
        )
    }
}

/** One persisted source-bearing row matched under the manual-compaction pre-reclaim namespace. */
public data class ManualCompactionPreReclaimMatch(
    public val intent: ResumeIntent,
    public val sourceEventId: String,
    public val row: IndexedAgentCommit,
) {
    init {
        val parsed = parseManualCompactionPreReclaimSourceId(sourceEventId)
        require(parsed != null && parsed.resumeIntent == intent) {
            "Pre-reclaim match sourceEventId must belong to intent=${intent.wireName}."
        }
    }

    public val invalidation: Continuation.Invalid?
        get() = (row.commit as? Continuation.Invalid)
            ?.takeIf { isManualCompactionPreReclaimCommit(it) }

    public val isValidPreReclaimRow: Boolean
        get() = invalidation != null
}

/**
 * Exact same-command result of querying all three [ResumeIntent] pre-reclaim source keys through a
 * frozen [TimelineHead] via [KodexAgentStorage.findSourceRow].
 *
 * A pre-reclaim match is strictly distinct from `control:` and never constitutes a terminal manual
 * compaction receipt.
 */
public sealed interface ManualCompactionPreReclaimLookup {
    /** None of the three [ResumeIntent] pre-reclaim keys exist for the command through `through`. */
    public data object NotFound : ManualCompactionPreReclaimLookup

    /**
     * Exactly one valid `Continuation.Invalid(compaction_detach)` pre-reclaim row exists across all
     * three intent keys, and its recorded [intent] equals the requested intent.
     */
    public data class Matched(
        public val commandId: String,
        public val intent: ResumeIntent,
        public val sourceEventId: String,
        public val row: IndexedAgentCommit,
        public val invalidation: Continuation.Invalid,
    ) : ManualCompactionPreReclaimLookup {
        init {
            require(sourceEventId == manualCompactionPreReclaimSourceId(commandId, intent)) {
                "Pre-reclaim sourceEventId must match (commandId, intent)."
            }
            require(row.commit == invalidation && isManualCompactionPreReclaimCommit(invalidation)) {
                "Pre-reclaim row must be Continuation.Invalid($CompactionDetachInvalidationReason)."
            }
        }
    }

    /**
     * Exactly one valid `Continuation.Invalid(compaction_detach)` pre-reclaim row exists across all
     * three intent keys, but its [existingIntent] differs from [requestedIntent].
     */
    public data class IntentConflict(
        public val commandId: String,
        public val existingIntent: ResumeIntent,
        public val requestedIntent: ResumeIntent,
        public val sourceEventId: String,
        public val row: IndexedAgentCommit,
        public val invalidation: Continuation.Invalid,
    ) : ManualCompactionPreReclaimLookup {
        init {
            require(existingIntent != requestedIntent) {
                "IntentConflict requires existingIntent != requestedIntent."
            }
            require(sourceEventId == manualCompactionPreReclaimSourceId(commandId, existingIntent)) {
                "Pre-reclaim sourceEventId must match (commandId, existingIntent)."
            }
            require(row.commit == invalidation && isManualCompactionPreReclaimCommit(invalidation)) {
                "Pre-reclaim conflict row must be Continuation.Invalid($CompactionDetachInvalidationReason)."
            }
        }
    }

    /**
     * Source conflict in the pre-reclaim namespace: either more than one [ResumeIntent] key is
     * committed for [commandId], or a matched source-bearing part is not a valid
     * `Continuation.Invalid(compaction_detach)` row.
     */
    public data class SourceConflict(
        public val commandId: String,
        public val requestedIntent: ResumeIntent,
        public val matches: List<ManualCompactionPreReclaimMatch>,
    ) : ManualCompactionPreReclaimLookup {
        init {
            require(commandId.isNotBlank() && '\u0000' !in commandId) {
                "commandId must be non-blank without NUL."
            }
            require(matches.isNotEmpty()) { "SourceConflict must contain at least one matched row." }
            require(matches.all { parseManualCompactionPreReclaimSourceId(it.sourceEventId)?.commandId == commandId }) {
                "All SourceConflict matches must belong to the same commandId."
            }
            require(matches.size > 1 || !matches.single().isValidPreReclaimRow) {
                "SourceConflict requires multiple intents or an invalid pre-reclaim row."
            }
        }
    }
}

/**
 * Queries all three [ResumeIntent] pre-reclaim source keys for [commandId] through [through] using
 * [KodexAgentStorage.findSourceRow].
 *
 * Always queries all three keys without short-circuiting so cross-intent collisions and invalid
 * source occupants are never masked, preserves exact multi-part identity and [TimelineHead]
 * revert-clock/head bounds, and never touches `control:<commandId>`.
 */
public suspend fun KodexAgentStorage.findManualCompactionPreReclaim(
    commandId: String,
    requestedIntent: ResumeIntent,
    through: TimelineHead,
    expectedAgentId: AgentId? = null,
): ManualCompactionPreReclaimLookup {
    requireMatchingAgentId(expectedAgentId)
    val keysByIntent = manualCompactionPreReclaimSourceIds(commandId)
    val matches = ArrayList<ManualCompactionPreReclaimMatch>(keysByIntent.size)
    for ((intent, sourceEventId) in keysByIntent) {
        val row = findSourceRow(sourceEventId, through) ?: continue
        matches += ManualCompactionPreReclaimMatch(
            intent = intent,
            sourceEventId = sourceEventId,
            row = row,
        )
    }
    if (matches.isEmpty()) return ManualCompactionPreReclaimLookup.NotFound
    if (matches.size > 1) {
        return ManualCompactionPreReclaimLookup.SourceConflict(
            commandId = commandId,
            requestedIntent = requestedIntent,
            matches = matches,
        )
    }
    val only = matches.single()
    val invalidation = only.invalidation
        ?: return ManualCompactionPreReclaimLookup.SourceConflict(
            commandId = commandId,
            requestedIntent = requestedIntent,
            matches = matches,
        )
    return if (only.intent == requestedIntent) {
        ManualCompactionPreReclaimLookup.Matched(
            commandId = commandId,
            intent = only.intent,
            sourceEventId = only.sourceEventId,
            row = only.row,
            invalidation = invalidation,
        )
    } else {
        ManualCompactionPreReclaimLookup.IntentConflict(
            commandId = commandId,
            existingIntent = only.intent,
            requestedIntent = requestedIntent,
            sourceEventId = only.sourceEventId,
            row = only.row,
            invalidation = invalidation,
        )
    }
}

/**
 * Ordered manual-compaction reconciliation result following WD34 D3.1 precedence:
 * 1. Narrow terminal receipt (`agent_compact_receipts`)
 * 2. Legacy `control:<commandId>` / commit-history terminal receipt ([compactionReceipt])
 * 3. Independent three-valued ACP cursor pre-reclaim source ([findManualCompactionPreReclaim])
 */
public sealed interface ManualCompactionSettlementLookup {
    /** No narrow receipt, legacy receipt/collision, or pre-reclaim row exists for the command. */
    public data object None : ManualCompactionSettlementLookup

    /** Step 1: exact narrow terminal receipt with matching [ResumeIntent]. */
    public data class NarrowTerminal(
        public val receipt: ManualCompactionReceipt,
    ) : ManualCompactionSettlementLookup

    /** Step 1: narrow terminal receipt exists with a conflicting [ResumeIntent]. */
    public data class NarrowIntentConflict(
        public val receipt: ManualCompactionReceipt,
        public val requestedIntent: ResumeIntent,
    ) : ManualCompactionSettlementLookup {
        init {
            require(receipt.resumeIntent != requestedIntent) {
                "NarrowIntentConflict requires receipt.resumeIntent != requestedIntent."
            }
        }
    }

    /** Step 2: legacy terminal compaction receipt (`CompactionPoint` or `CompactionRejected`). */
    public data class LegacyTerminal(
        public val terminal: IndexedAgentCommit,
        public val sourceOccupied: Boolean,
    ) : ManualCompactionSettlementLookup

    /** Step 2: `control:<commandId>` is occupied by a non-compaction row. */
    public data class LegacySourceConflict(
        public val commandId: String,
    ) : ManualCompactionSettlementLookup {
        init {
            require(commandId.isNotBlank() && '\u0000' !in commandId) {
                "commandId must be non-blank without NUL."
            }
        }
    }

    /**
     * Step 3: no terminal receipt exists, but ACP cursor pre-reclaim already committed for the same
     * `(commandId, requestedIntent)`. Not a terminal receipt: callers must settle strictly as local
     * `Unchanged` with unconfirmed remote effect rather than re-dispatching or falling back to summary.
     */
    public data class PreReclaimed(
        public val match: ManualCompactionPreReclaimLookup.Matched,
    ) : ManualCompactionSettlementLookup

    /** Step 3: pre-reclaim row exists under a different [ResumeIntent]. */
    public data class PreReclaimIntentConflict(
        public val conflict: ManualCompactionPreReclaimLookup.IntentConflict,
    ) : ManualCompactionSettlementLookup

    /** Step 3: pre-reclaim namespace contains multiple intents or an invalid occupant. */
    public data class PreReclaimSourceConflict(
        public val conflict: ManualCompactionPreReclaimLookup.SourceConflict,
    ) : ManualCompactionSettlementLookup
}

/**
 * Reconciles a manual compaction command in strict WD34 D3.1 precedence:
 * 1. Narrow receipt ([KodexAgentStorage.getManualCompactionReceipt]) when an effective `agentId` is available
 * 2. Legacy `control:<commandId>` receipt ([compactionReceipt]) through [through]
 * 3. All three [ResumeIntent] pre-reclaim source keys ([findManualCompactionPreReclaim]) through [through]
 */
public suspend fun KodexAgentStorage.lookupManualCompactionSettlement(
    commandId: String,
    requestedIntent: ResumeIntent,
    through: TimelineHead,
    agentId: AgentId? = null,
): ManualCompactionSettlementLookup {
    require(commandId.isNotBlank() && '\u0000' !in commandId) {
        "commandId must be non-blank without NUL."
    }
    requireMatchingAgentId(agentId)
    val effectiveAgentId = agentId ?: this.agentId
    if (effectiveAgentId != null) {
        val narrow = getManualCompactionReceipt(effectiveAgentId, commandId)
        if (narrow != null) {
            return if (narrow.resumeIntent == requestedIntent) {
                ManualCompactionSettlementLookup.NarrowTerminal(narrow)
            } else {
                ManualCompactionSettlementLookup.NarrowIntentConflict(narrow, requestedIntent)
            }
        }
    }
    val legacy = compactionReceipt(commandId, through)
    legacy.terminal?.let { terminal ->
        return ManualCompactionSettlementLookup.LegacyTerminal(
            terminal = terminal,
            sourceOccupied = legacy.sourceOccupied,
        )
    }
    if (legacy.sourceOccupied) {
        return ManualCompactionSettlementLookup.LegacySourceConflict(commandId)
    }
    return when (
        val preReclaim = findManualCompactionPreReclaim(
            commandId = commandId,
            requestedIntent = requestedIntent,
            through = through,
            expectedAgentId = effectiveAgentId,
        )
    ) {
        ManualCompactionPreReclaimLookup.NotFound -> ManualCompactionSettlementLookup.None
        is ManualCompactionPreReclaimLookup.Matched -> ManualCompactionSettlementLookup.PreReclaimed(preReclaim)
        is ManualCompactionPreReclaimLookup.IntentConflict ->
            ManualCompactionSettlementLookup.PreReclaimIntentConflict(preReclaim)
        is ManualCompactionPreReclaimLookup.SourceConflict ->
            ManualCompactionSettlementLookup.PreReclaimSourceConflict(preReclaim)
    }
}
