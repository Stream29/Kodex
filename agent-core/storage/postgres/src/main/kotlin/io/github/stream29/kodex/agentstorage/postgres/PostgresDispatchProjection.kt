package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPrivateBinding
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfigSerializer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.contract.CommitGroupPageDirection
import io.github.stream29.kodex.agentstorage.contract.CommitGroupPart
import io.github.stream29.kodex.agentstorage.contract.DispatchFact
import io.github.stream29.kodex.agentstorage.contract.DispatchFactKind
import io.github.stream29.kodex.agentstorage.contract.DispatchFactPage
import io.github.stream29.kodex.agentstorage.contract.DispatchFactRow
import io.github.stream29.kodex.agentstorage.contract.DispatchRequestDiagnostics
import io.github.stream29.kodex.agentstorage.contract.toCoarseCommitTypes
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.sql.Connection
import java.sql.ResultSet
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext

private val DispatchIndexEventSteerWireType: String = CommitType.IndexEventSteer.wireName
private val DispatchWorkEventWireType: String = CommitType.WorkEvent.wireName
private val DispatchResumeWireType: String = CommitType.Resume.wireName
private val DispatchSettingsWireType: String = CommitType.SnapshotLlmSettings.wireName
private val DispatchProviderRequestWireType: String = CommitType.LogProviderRequest.wireName
private val DispatchLogOtherWireType: String = CommitType.LogOther.wireName
private val DispatchAssistantFinalWireType: String = CommitType.AssistantMessageFinal.wireName
private val DispatchCompletedSuccessWireType: String = CommitType.CompletedSuccess.wireName
private val DispatchCompletedFailureWireType: String = CommitType.CompletedFailure.wireName
private val DispatchContinuationWireType: String = CommitType.Continuation.wireName

private val DispatchTurnAbortedLeafType: String =
    IndexEvent.Steer.TurnAborted.serializer().descriptor.serialName
private val DispatchProviderResponseLeafType: String =
    LlmRequestMeta.Response.serializer().descriptor.serialName
private val DispatchResponsesObservationLeafType: String =
    StableResponsesObservation.serializer().descriptor.serialName
private val DispatchRetryLeafType: String =
    StableRetry.serializer().descriptor.serialName
private val DispatchContinuationAcpLeafType: String =
    Continuation.Acp.serializer().descriptor.serialName
private val DispatchContinuationInvalidLeafType: String =
    Continuation.Invalid.serializer().descriptor.serialName
private val DispatchContinuationResponsesLeafType: String =
    Continuation.Responses.serializer().descriptor.serialName
private val DispatchContinuationGeminiLeafType: String =
    Continuation.Gemini.serializer().descriptor.serialName

internal data class RawDispatchFactRow(
    val commitIndex: Long,
    val partIndex: Int,
    val wireType: String,
    val sourceEventId: String?,
    val factJson: String,
    val groupParts: List<CommitGroupPart>,
)

internal data class RawDispatchFactPage(
    val rows: ArrayDeque<RawDispatchFactRow>,
    val hasMore: Boolean,
)

/**
 * Executes one single-query narrow projection over `agent_commits` using existing PG33 indexes:
 * - `idx_agent_commits_agent_type_index` `(agent_id, commit_type, commit_index, part_index)`
 *   for per-type ordered B-tree scans bounded by `(afterExclusive, last]`, and
 * - `idx_agent_commits_agent_index_part` `(agent_id, commit_index, part_index) INCLUDE (commit_type)`
 *   for index-only complete intra-group part layout aggregation.
 *
 * Filters bounds, coarse types, and leaf discriminators BEFORE counting [limit] and projects only
 * narrow scalar/identity JSONB fields—never fetching full checkpoints, completed tools, message
 * bodies, Gemini wire steps, or settings instructions/option catalogs.
 */
internal fun queryDispatchFactPage(
    jdbc: Connection,
    sqlAgentId: Int,
    kinds: Set<DispatchFactKind>,
    afterExclusive: HistoryPosition?,
    last: HistoryPosition,
    limit: Int,
    direction: CommitGroupPageDirection,
): RawDispatchFactPage {
    val wireTypes = kinds.toCoarseCommitTypes().map { it.wireName }
    if (wireTypes.isEmpty()) return RawDispatchFactPage(ArrayDeque(), hasMore = false)
    val singleType = wireTypes.singleOrNull()
    val includesRequestOutcome = DispatchFactKind.RequestOutcome in kinds
    val afterCommit = afterExclusive?.commitIndex ?: 0L
    val afterPart = afterExclusive?.partIndex ?: 0

    if (limit == 0) {
        val hasMore = probeDispatchFactExists(
            jdbc = jdbc,
            sqlAgentId = sqlAgentId,
            wireTypes = wireTypes,
            singleType = singleType,
            includesRequestOutcome = includesRequestOutcome,
            afterCommit = afterCommit,
            afterPart = afterPart,
            last = last,
        )
        return RawDispatchFactPage(ArrayDeque(), hasMore = hasMore)
    }

    val order = when (direction) {
        CommitGroupPageDirection.First -> "ASC"
        CommitGroupPageDirection.Last -> "DESC"
    }
    val unlimited = limit == Int.MAX_VALUE
    val probeLimit = if (unlimited) Long.MAX_VALUE else limit.toLong() + 1L
    val payloadSql = dispatchFactPayloadSql("c")

    val sql = when {
        unlimited && singleType != null -> {
            val leafPredicate = leafPredicateSql("a", "a.commit_type", includesRequestOutcome)
            """
            WITH visible AS MATERIALIZED (
                SELECT a.commit_index, a.part_index
                FROM agent_commits a
                WHERE a.agent_id = ?
                  AND a.commit_type = ?
                  AND (a.commit_index, a.part_index) > (?, ?)
                  AND (a.commit_index, a.part_index) <= (?, ?)
                  $leafPredicate
            ),
            visible_groups AS (
                SELECT g.commit_index, gp.group_part_indices, gp.group_part_types
                FROM (SELECT DISTINCT commit_index FROM visible) g
                CROSS JOIN LATERAL (
                    SELECT array_agg(p.part_index ORDER BY p.part_index ASC) AS group_part_indices,
                           array_agg(p.commit_type ORDER BY p.part_index ASC) AS group_part_types
                    FROM agent_commits p
                    WHERE p.agent_id = ?
                      AND p.commit_index = g.commit_index
                ) gp
            )
            SELECT FALSE AS has_more,
                   c.commit_index,
                   c.part_index,
                   c.commit_type,
                   CASE WHEN c.commit_type = '$DispatchResumeWireType' THEN c.source_event_id ELSE NULL END AS source_event_id,
                   ($payloadSql)::text AS fact_json,
                   vg.group_part_indices,
                   vg.group_part_types
            FROM visible v
            JOIN agent_commits c
              ON c.agent_id = ?
             AND c.commit_index = v.commit_index
             AND c.part_index = v.part_index
            JOIN visible_groups vg
              ON vg.commit_index = v.commit_index
            ORDER BY c.commit_index ASC, c.part_index ASC
            """.trimIndent()
        }
        unlimited -> {
            val leafPredicate = leafPredicateSql("a", "t.commit_type", includesRequestOutcome)
            """
            WITH visible AS MATERIALIZED (
                SELECT m.commit_index, m.part_index
                FROM unnest(?::text[]) AS t(commit_type)
                CROSS JOIN LATERAL (
                    SELECT a.commit_index, a.part_index
                    FROM agent_commits a
                    WHERE a.agent_id = ?
                      AND a.commit_type = t.commit_type
                      AND (a.commit_index, a.part_index) > (?, ?)
                      AND (a.commit_index, a.part_index) <= (?, ?)
                      $leafPredicate
                ) m
            ),
            visible_groups AS (
                SELECT g.commit_index, gp.group_part_indices, gp.group_part_types
                FROM (SELECT DISTINCT commit_index FROM visible) g
                CROSS JOIN LATERAL (
                    SELECT array_agg(p.part_index ORDER BY p.part_index ASC) AS group_part_indices,
                           array_agg(p.commit_type ORDER BY p.part_index ASC) AS group_part_types
                    FROM agent_commits p
                    WHERE p.agent_id = ?
                      AND p.commit_index = g.commit_index
                ) gp
            )
            SELECT FALSE AS has_more,
                   c.commit_index,
                   c.part_index,
                   c.commit_type,
                   CASE WHEN c.commit_type = '$DispatchResumeWireType' THEN c.source_event_id ELSE NULL END AS source_event_id,
                   ($payloadSql)::text AS fact_json,
                   vg.group_part_indices,
                   vg.group_part_types
            FROM visible v
            JOIN agent_commits c
              ON c.agent_id = ?
             AND c.commit_index = v.commit_index
             AND c.part_index = v.part_index
            JOIN visible_groups vg
              ON vg.commit_index = v.commit_index
            ORDER BY c.commit_index ASC, c.part_index ASC
            """.trimIndent()
        }
        singleType != null -> {
            val leafPredicate = leafPredicateSql("a", "a.commit_type", includesRequestOutcome)
            """
            WITH probed AS MATERIALIZED (
                SELECT a.commit_index, a.part_index
                FROM agent_commits a
                WHERE a.agent_id = ?
                  AND a.commit_type = ?
                  AND (a.commit_index, a.part_index) > (?, ?)
                  AND (a.commit_index, a.part_index) <= (?, ?)
                  $leafPredicate
                ORDER BY a.commit_index $order, a.part_index $order
                LIMIT ?
            ),
            visible AS MATERIALIZED (
                SELECT commit_index, part_index
                FROM probed
                ORDER BY commit_index $order, part_index $order
                LIMIT ?
            ),
            visible_groups AS (
                SELECT g.commit_index, gp.group_part_indices, gp.group_part_types
                FROM (SELECT DISTINCT commit_index FROM visible) g
                CROSS JOIN LATERAL (
                    SELECT array_agg(p.part_index ORDER BY p.part_index ASC) AS group_part_indices,
                           array_agg(p.commit_type ORDER BY p.part_index ASC) AS group_part_types
                    FROM agent_commits p
                    WHERE p.agent_id = ?
                      AND p.commit_index = g.commit_index
                ) gp
            )
            SELECT (SELECT COUNT(*) > ? FROM probed) AS has_more,
                   c.commit_index,
                   c.part_index,
                   c.commit_type,
                   CASE WHEN c.commit_type = '$DispatchResumeWireType' THEN c.source_event_id ELSE NULL END AS source_event_id,
                   ($payloadSql)::text AS fact_json,
                   vg.group_part_indices,
                   vg.group_part_types
            FROM visible v
            JOIN agent_commits c
              ON c.agent_id = ?
             AND c.commit_index = v.commit_index
             AND c.part_index = v.part_index
            JOIN visible_groups vg
              ON vg.commit_index = v.commit_index
            ORDER BY c.commit_index ASC, c.part_index ASC
            """.trimIndent()
        }
        else -> {
            val leafPredicate = leafPredicateSql("a", "t.commit_type", includesRequestOutcome)
            """
            WITH probed AS MATERIALIZED (
                SELECT m.commit_index, m.part_index
                FROM unnest(?::text[]) AS t(commit_type)
                CROSS JOIN LATERAL (
                    SELECT a.commit_index, a.part_index
                    FROM agent_commits a
                    WHERE a.agent_id = ?
                      AND a.commit_type = t.commit_type
                      AND (a.commit_index, a.part_index) > (?, ?)
                      AND (a.commit_index, a.part_index) <= (?, ?)
                      $leafPredicate
                    ORDER BY a.commit_index $order, a.part_index $order
                    LIMIT ?
                ) m
                ORDER BY m.commit_index $order, m.part_index $order
                LIMIT ?
            ),
            visible AS MATERIALIZED (
                SELECT commit_index, part_index
                FROM probed
                ORDER BY commit_index $order, part_index $order
                LIMIT ?
            ),
            visible_groups AS (
                SELECT g.commit_index, gp.group_part_indices, gp.group_part_types
                FROM (SELECT DISTINCT commit_index FROM visible) g
                CROSS JOIN LATERAL (
                    SELECT array_agg(p.part_index ORDER BY p.part_index ASC) AS group_part_indices,
                           array_agg(p.commit_type ORDER BY p.part_index ASC) AS group_part_types
                    FROM agent_commits p
                    WHERE p.agent_id = ?
                      AND p.commit_index = g.commit_index
                ) gp
            )
            SELECT (SELECT COUNT(*) > ? FROM probed) AS has_more,
                   c.commit_index,
                   c.part_index,
                   c.commit_type,
                   CASE WHEN c.commit_type = '$DispatchResumeWireType' THEN c.source_event_id ELSE NULL END AS source_event_id,
                   ($payloadSql)::text AS fact_json,
                   vg.group_part_indices,
                   vg.group_part_types
            FROM visible v
            JOIN agent_commits c
              ON c.agent_id = ?
             AND c.commit_index = v.commit_index
             AND c.part_index = v.part_index
            JOIN visible_groups vg
              ON vg.commit_index = v.commit_index
            ORDER BY c.commit_index ASC, c.part_index ASC
            """.trimIndent()
        }
    }

    val typeArray = if (singleType == null) jdbc.createArrayOf("text", wireTypes.toTypedArray()) else null
    try {
        jdbc.prepareStatement(sql).use { stmt ->
            var idx = 1
            if (singleType != null) {
                stmt.setInt(idx++, sqlAgentId)
                stmt.setString(idx++, singleType)
            } else {
                stmt.setArray(idx++, checkNotNull(typeArray))
                stmt.setInt(idx++, sqlAgentId)
            }
            stmt.setLong(idx++, afterCommit)
            stmt.setInt(idx++, afterPart)
            stmt.setLong(idx++, last.commitIndex)
            stmt.setInt(idx++, last.partIndex)
            if (!unlimited) {
                stmt.setLong(idx++, probeLimit)
                if (singleType == null) {
                    stmt.setLong(idx++, probeLimit)
                }
                stmt.setInt(idx++, limit)
            }
            stmt.setInt(idx++, sqlAgentId)
            if (!unlimited) {
                stmt.setLong(idx++, limit.toLong())
            }
            stmt.setInt(idx, sqlAgentId)

            stmt.executeQuery().use { rs ->
                val rows = ArrayDeque<RawDispatchFactRow>()
                var hasMore = false
                while (rs.next()) {
                    hasMore = rs.getBoolean("has_more")
                    val commitIndex = rs.getLong("commit_index")
                    val partIndex = rs.getInt("part_index")
                    val wireType = rs.getString("commit_type")
                        ?: error("Dispatch fact query returned NULL commit_type at ($commitIndex, $partIndex).")
                    val sourceEventId = rs.getString("source_event_id")
                    val factJson = rs.getString("fact_json")
                        ?: error("Dispatch fact query returned NULL fact_json at ($commitIndex, $partIndex).")
                    val groupParts = parseGroupParts(rs, commitIndex)
                    rows.addLast(
                        RawDispatchFactRow(
                            commitIndex = commitIndex,
                            partIndex = partIndex,
                            wireType = wireType,
                            sourceEventId = sourceEventId,
                            factJson = factJson,
                            groupParts = groupParts,
                        ),
                    )
                }
                return RawDispatchFactPage(rows = rows, hasMore = if (unlimited) false else hasMore)
            }
        }
    } finally {
        typeArray?.free()
    }
}

private fun probeDispatchFactExists(
    jdbc: Connection,
    sqlAgentId: Int,
    wireTypes: List<String>,
    singleType: String?,
    includesRequestOutcome: Boolean,
    afterCommit: Long,
    afterPart: Int,
    last: HistoryPosition,
): Boolean {
    val sql = if (singleType != null) {
        val leafPredicate = leafPredicateSql("a", "a.commit_type", includesRequestOutcome)
        """
        SELECT EXISTS (
            SELECT 1
            FROM agent_commits a
            WHERE a.agent_id = ?
              AND a.commit_type = ?
              AND (a.commit_index, a.part_index) > (?, ?)
              AND (a.commit_index, a.part_index) <= (?, ?)
              $leafPredicate
            LIMIT 1
        )
        """.trimIndent()
    } else {
        val leafPredicate = leafPredicateSql("a", "t.commit_type", includesRequestOutcome)
        """
        SELECT EXISTS (
            SELECT 1
            FROM unnest(?::text[]) AS t(commit_type)
            CROSS JOIN LATERAL (
                SELECT 1
                FROM agent_commits a
                WHERE a.agent_id = ?
                  AND a.commit_type = t.commit_type
                  AND (a.commit_index, a.part_index) > (?, ?)
                  AND (a.commit_index, a.part_index) <= (?, ?)
                  $leafPredicate
                LIMIT 1
            ) m
            LIMIT 1
        )
        """.trimIndent()
    }
    val typeArray = if (singleType == null) jdbc.createArrayOf("text", wireTypes.toTypedArray()) else null
    try {
        jdbc.prepareStatement(sql).use { stmt ->
            var idx = 1
            if (singleType != null) {
                stmt.setInt(idx++, sqlAgentId)
                stmt.setString(idx++, singleType)
            } else {
                stmt.setArray(idx++, checkNotNull(typeArray))
                stmt.setInt(idx++, sqlAgentId)
            }
            stmt.setLong(idx++, afterCommit)
            stmt.setInt(idx++, afterPart)
            stmt.setLong(idx++, last.commitIndex)
            stmt.setInt(idx, last.partIndex)
            stmt.executeQuery().use { rs ->
                return rs.next() && rs.getBoolean(1)
            }
        }
    } finally {
        typeArray?.free()
    }
}

private fun leafPredicateSql(
    tableAlias: String,
    typeExpr: String,
    includesRequestOutcome: Boolean,
): String = if (!includesRequestOutcome) {
    ""
} else {
    """
    AND ($typeExpr <> '$DispatchProviderRequestWireType' OR $tableAlias.payload->>'type' = '$DispatchProviderResponseLeafType')
    AND ($typeExpr <> '$DispatchLogOtherWireType' OR $tableAlias.payload->>'type' IN ('$DispatchResponsesObservationLeafType', '$DispatchRetryLeafType'))
    """.trimIndent()
}

private fun dispatchFactPayloadSql(alias: String): String {
    val p = "$alias.payload"
    val ct = "$alias.commit_type"
    return """
        CASE
            WHEN $ct = '$DispatchIndexEventSteerWireType' THEN jsonb_build_object(
                'type', $p->'type'
            )
            WHEN $ct = '$DispatchWorkEventWireType' THEN jsonb_build_object(
                'type', $p->'type'
            )
            WHEN $ct = '$DispatchResumeWireType' THEN jsonb_build_object(
                'type', $p->'type',
                'reason', $p->'reason'
            )
            WHEN $ct = '$DispatchSettingsWireType' THEN jsonb_build_object(
                'type', $p->'type',
                'cwd', $p->'cwd',
                'runner_type', $p#>'{runner,type}',
                'provider_config', $p#>'{runner,providerConfig}',
                'frozen_default_model', CASE
                    WHEN $p#>>'{runner,type}' = 'acp' THEN $p#>'{runner,frozenDefaultModel}'
                    ELSE NULL
                END
            )
            WHEN $ct = '$DispatchProviderRequestWireType' THEN jsonb_build_object(
                'type', $p->'type',
                'timing_scope', $p->'timing_scope',
                'diagnostics_invalid', ($p->'diagnostics') IS NOT NULL
                    AND jsonb_typeof($p->'diagnostics') NOT IN ('null', 'object'),
                'requested_model', $p#>'{diagnostics,requested_model}',
                'responses_present', ($p#>'{diagnostics,responses}') IS NOT NULL
                    AND jsonb_typeof($p#>'{diagnostics,responses}') <> 'null',
                'responses_is_object', jsonb_typeof($p#>'{diagnostics,responses}') = 'object',
                'logical_request_id', $p#>'{diagnostics,responses,logical_request_id}',
                'provider_id', $p#>'{diagnostics,responses,provider_id}',
                'started_at', $p#>'{diagnostics,responses,started_at}',
                'outcome', $p#>'{diagnostics,responses,outcome}',
                'reason', $p#>'{diagnostics,responses,reason}',
                'attempts_count', CASE
                    WHEN jsonb_typeof($p#>'{diagnostics,responses,attempts}') = 'array'
                        THEN to_jsonb(jsonb_array_length($p#>'{diagnostics,responses,attempts}'))
                    WHEN ($p#>'{diagnostics,responses,attempts}') IS NULL
                        THEN NULL::jsonb
                    ELSE to_jsonb(-1)
                END,
                'private_binding', $p->'private_binding'
            )
            WHEN $ct = '$DispatchLogOtherWireType' AND $p->>'type' = '$DispatchResponsesObservationLeafType' THEN jsonb_build_object(
                'type', $p->'type',
                'diagnostics_invalid', ($p->'diagnostics') IS NULL
                    OR jsonb_typeof($p->'diagnostics') <> 'object',
                'requested_model', $p#>'{diagnostics,requested_model}',
                'responses_present', ($p#>'{diagnostics,responses}') IS NOT NULL
                    AND jsonb_typeof($p#>'{diagnostics,responses}') <> 'null',
                'responses_is_object', jsonb_typeof($p#>'{diagnostics,responses}') = 'object',
                'logical_request_id', $p#>'{diagnostics,responses,logical_request_id}',
                'provider_id', $p#>'{diagnostics,responses,provider_id}',
                'started_at', $p#>'{diagnostics,responses,started_at}',
                'outcome', $p#>'{diagnostics,responses,outcome}',
                'reason', $p#>'{diagnostics,responses,reason}',
                'attempts_count', CASE
                    WHEN jsonb_typeof($p#>'{diagnostics,responses,attempts}') = 'array'
                        THEN to_jsonb(jsonb_array_length($p#>'{diagnostics,responses,attempts}'))
                    WHEN ($p#>'{diagnostics,responses,attempts}') IS NULL
                        THEN NULL::jsonb
                    ELSE to_jsonb(-1)
                END
            )
            WHEN $ct = '$DispatchLogOtherWireType' AND $p->>'type' = '$DispatchRetryLeafType' THEN jsonb_build_object(
                'type', $p->'type',
                'attempt', $p->'attempt',
                'recovery_scope', $p->'recovery_scope'
            )
            WHEN $ct = '$DispatchAssistantFinalWireType' THEN jsonb_build_object(
                'type', $p->'type',
                'alert_kind', $p->'alert_kind'
            )
            WHEN $ct = '$DispatchCompletedSuccessWireType' THEN jsonb_build_object(
                'type', $p->'type'
            )
            WHEN $ct = '$DispatchCompletedFailureWireType' THEN jsonb_build_object(
                'type', $p->'type',
                'abort_reason', $p->'abort_reason'
            )
            WHEN $ct = '$DispatchContinuationWireType' AND $p->>'type' = '$DispatchContinuationAcpLeafType' THEN jsonb_build_object(
                'type', $p->'type',
                'clientConfigId', $p->'clientConfigId',
                'cwd', $p->'cwd',
                'externalSessionId', $p->'externalSessionId',
                'lastDispatchedCommitIndex', $p->'lastDispatchedCommitIndex',
                'waitingForAskIds', $p->'waitingForAskIds'
            )
            WHEN $ct = '$DispatchContinuationWireType' AND $p->>'type' = '$DispatchContinuationInvalidLeafType' THEN jsonb_build_object(
                'type', $p->'type',
                'reason', $p->'reason',
                'historyUpperBound', $p->'historyUpperBound'
            )
            WHEN $ct = '$DispatchContinuationWireType' THEN jsonb_build_object(
                'type', $p->'type'
            )
            ELSE '{}'::jsonb
        END
    """.trimIndent()
}

private fun parseGroupParts(rs: ResultSet, commitIndex: Long): List<CommitGroupPart> {
    val indicesSqlArray = rs.getArray("group_part_indices")
        ?: error("Missing group_part_indices at commit $commitIndex.")
    val typesSqlArray = rs.getArray("group_part_types")
        ?: run {
            indicesSqlArray.free()
            error("Missing group_part_types at commit $commitIndex.")
        }
    try {
        val rawIndices = indicesSqlArray.array as? Array<*>
            ?: error("Unexpected group_part_indices array payload at commit $commitIndex.")
        val rawTypes = typesSqlArray.array as? Array<*>
            ?: error("Unexpected group_part_types array payload at commit $commitIndex.")
        check(rawIndices.size == rawTypes.size && rawIndices.isNotEmpty()) {
            "Mismatched group part arrays at commit $commitIndex: indices=${rawIndices.size}, types=${rawTypes.size}."
        }
        return List(rawIndices.size) { i ->
            val partIndex = (rawIndices[i] as? Number)?.toInt()
                ?: error("Unexpected part_index element at commit $commitIndex[$i].")
            val wireType = rawTypes[i] as? String
                ?: error("Unexpected commit_type element at commit $commitIndex[$i].")
            CommitGroupPart(partIndex = partIndex, commitType = CommitType.fromWireName(wireType))
        }
    } finally {
        try {
            indicesSqlArray.free()
        } finally {
            typesSqlArray.free()
        }
    }
}

internal suspend fun decodeDispatchFactPage(
    raw: RawDispatchFactPage,
    inSnapshot: Boolean,
): DispatchFactPage {
    if (raw.rows.isEmpty()) return DispatchFactPage(emptyList(), raw.hasMore)
    fun drain(context: CoroutineContext): List<DispatchFactRow> {
        val items = ArrayList<DispatchFactRow>(raw.rows.size)
        while (raw.rows.isNotEmpty()) {
            context.ensureActive()
            items.add(decodeDispatchFactRow(raw.rows.removeFirst()))
        }
        return items
    }
    val items = if (inSnapshot) {
        drain(currentCoroutineContext())
    } else {
        withContext(Dispatchers.Default) { drain(coroutineContext) }
    }
    return DispatchFactPage(items = items, hasMore = raw.hasMore)
}

private fun decodeDispatchFactRow(raw: RawDispatchFactRow): DispatchFactRow {
    val position = HistoryPosition(raw.commitIndex, raw.partIndex)
    val commitType = CommitType.fromWireName(raw.wireType)
    val obj = OpenAiJsonCodec.parseToJsonElement(raw.factJson).jsonObject
    val fact: DispatchFact = when (commitType) {
        CommitType.IndexEventSteer -> decodeSteerFact(obj, position)
        CommitType.WorkEvent -> decodeWorkEventFact(obj, position)
        CommitType.Resume -> decodeResumeFact(obj, raw.sourceEventId, position)
        CommitType.SnapshotLlmSettings -> decodeSettingsFact(obj, position)
        CommitType.LogProviderRequest -> decodeProviderResponseFact(obj, position)
        CommitType.LogOther -> decodeLogOtherFact(obj, position)
        CommitType.AssistantMessageFinal -> decodeAssistantFinalFact(obj, position)
        CommitType.CompletedSuccess -> decodeCompletedSuccessFact(obj, position)
        CommitType.CompletedFailure -> decodeCompletedFailureFact(obj, position)
        CommitType.Continuation -> decodeContinuationFact(obj, position)
        else -> error("Unexpected commit_type '${commitType.wireName}' in narrow dispatch fact projection at $position.")
    }
    return DispatchFactRow(
        position = position,
        fact = fact,
        groupParts = raw.groupParts,
    )
}

private fun decodeSteerFact(obj: JsonObject, pos: HistoryPosition): DispatchFact.BusinessBoundary {
    val leaf = obj.requireString("type", pos)
    val kind = when {
        leaf == DispatchTurnAbortedLeafType -> DispatchFact.BusinessBoundary.Kind.TurnAborted
        leaf.startsWith("$DispatchIndexEventSteerWireType.") -> DispatchFact.BusinessBoundary.Kind.SteerInput
        else -> error("Unexpected IndexEvent.Steer leaf type '$leaf' at $pos.")
    }
    return DispatchFact.BusinessBoundary(kind)
}

private fun decodeWorkEventFact(obj: JsonObject, pos: HistoryPosition): DispatchFact.BusinessBoundary {
    val leaf = obj.requireString("type", pos)
    check(leaf.startsWith("$DispatchWorkEventWireType.")) {
        "Unexpected Work.Event leaf type '$leaf' at $pos."
    }
    return DispatchFact.BusinessBoundary(DispatchFact.BusinessBoundary.Kind.WorkEvent)
}

private fun decodeResumeFact(
    obj: JsonObject,
    sourceEventId: String?,
    pos: HistoryPosition,
): DispatchFact.Resume {
    val leaf = obj.requireString("type", pos)
    check(leaf == DispatchResumeWireType) { "Unexpected Resume leaf type '$leaf' at $pos." }
    val reasonEl = obj["reason"]
    val reason = if (reasonEl == null || reasonEl is JsonNull) {
        null
    } else {
        OpenAiJsonCodec.decodeFromJsonElement(ResumeReason.serializer(), reasonEl)
    }
    return DispatchFact.Resume(reason = reason, sourceEventId = sourceEventId)
}

private fun decodeSettingsFact(obj: JsonObject, pos: HistoryPosition): DispatchFact.Settings {
    val leaf = obj.requireString("type", pos)
    check(leaf == DispatchSettingsWireType) {
        "Unexpected Snapshot.LlmSettings leaf type '$leaf' at $pos."
    }
    val cwdEl = obj["cwd"] ?: error("Missing settings cwd at $pos.")
    val cwd = OpenAiJsonCodec.decodeFromJsonElement(AgentCwd.serializer(), cwdEl)
    val runnerType = obj.requireString("runner_type", pos)
    val providerConfigObj = obj["provider_config"] as? JsonObject
        ?: error("Missing or non-object settings runner.providerConfig at $pos.")
    val existingType = providerConfigObj["type"]
    if (existingType != null) {
        val existingTypeStr = (existingType as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: error("Malformed settings providerConfig.type at $pos.")
        check(existingTypeStr == runnerType) {
            "Mismatched runner type '$runnerType' and providerConfig type '$existingTypeStr' at $pos."
        }
    }
    val mergedConfig = JsonObject(providerConfigObj + ("type" to JsonPrimitive(runnerType)))
    val providerConfig = OpenAiJsonCodec.decodeFromJsonElement(RecordedLlmConfigSerializer, mergedConfig)
    val acpFrozenDefaultModel = if (runnerType == "acp") {
        obj.optionalString("frozen_default_model", pos)
    } else {
        null
    }
    return DispatchFact.Settings(
        cwd = cwd,
        providerConfig = providerConfig,
        acpFrozenDefaultModel = acpFrozenDefaultModel,
    )
}

private fun decodeProviderResponseFact(obj: JsonObject, pos: HistoryPosition): DispatchFact.ProviderResponse {
    val leaf = obj.requireString("type", pos)
    check(leaf == DispatchProviderResponseLeafType) {
        "Unexpected Log.ProviderRequest leaf type '$leaf' at $pos."
    }
    val timingScopeEl = obj["timing_scope"]
    val timingScope = if (timingScopeEl == null || timingScopeEl is JsonNull) {
        LlmRequestMeta.ResponseTimingScope.ModelResponse
    } else {
        OpenAiJsonCodec.decodeFromJsonElement(LlmRequestMeta.ResponseTimingScope.serializer(), timingScopeEl)
    }
    check(!obj.requireBoolean("diagnostics_invalid", pos)) {
        "Malformed diagnostics (expected JSON object or null) in Log.ProviderRequest.Response at $pos."
    }
    val requestedModel = obj.optionalString("requested_model", pos)
    val diagnostics = decodeDispatchRequestDiagnostics(obj, pos)
    val privateBindingEl = obj["private_binding"]
    val privateBinding = if (privateBindingEl == null || privateBindingEl is JsonNull) {
        null
    } else {
        OpenAiJsonCodec.decodeFromJsonElement(CompactionPrivateBinding.serializer(), privateBindingEl)
    }
    return DispatchFact.ProviderResponse(
        timingScope = timingScope,
        requestedModel = requestedModel,
        diagnostics = diagnostics,
        privateBinding = privateBinding,
    )
}

private fun decodeLogOtherFact(obj: JsonObject, pos: HistoryPosition): DispatchFact =
    when (val leaf = obj.requireString("type", pos)) {
        DispatchResponsesObservationLeafType -> {
            check(!obj.requireBoolean("diagnostics_invalid", pos)) {
                "Missing or malformed diagnostics (expected JSON object) in Log.Other.ResponsesObservation at $pos."
            }
            DispatchFact.ResponsesObservation(
                requestedModel = obj.optionalString("requested_model", pos),
                diagnostics = decodeDispatchRequestDiagnostics(obj, pos),
            )
        }
        DispatchRetryLeafType -> DispatchFact.Retry(
            attempt = obj.requireInt("attempt", pos),
            recoveryScope = obj.optionalString("recovery_scope", pos),
        )
        else -> error("Unexpected Log.Other leaf type '$leaf' at $pos.")
    }

private fun decodeAssistantFinalFact(obj: JsonObject, pos: HistoryPosition): DispatchFact.AssistantFinal {
    val leaf = obj.requireString("type", pos)
    check(leaf == DispatchAssistantFinalWireType) {
        "Unexpected AssistantMessage.Final leaf type '$leaf' at $pos."
    }
    return DispatchFact.AssistantFinal(alertKind = obj.optionalString("alert_kind", pos))
}

private fun decodeCompletedSuccessFact(obj: JsonObject, pos: HistoryPosition): DispatchFact.CompletedSuccess {
    val leaf = obj.requireString("type", pos)
    check(leaf == DispatchCompletedSuccessWireType) {
        "Unexpected Completed.Success leaf type '$leaf' at $pos."
    }
    return DispatchFact.CompletedSuccess
}

private fun decodeCompletedFailureFact(obj: JsonObject, pos: HistoryPosition): DispatchFact.CompletedFailure {
    val leaf = obj.requireString("type", pos)
    check(leaf == DispatchCompletedFailureWireType) {
        "Unexpected Completed.Failure leaf type '$leaf' at $pos."
    }
    val abortReasonEl = obj["abort_reason"]
    val abortReason = if (abortReasonEl == null || abortReasonEl is JsonNull) {
        null
    } else {
        OpenAiJsonCodec.decodeFromJsonElement(TurnAbortReason.serializer(), abortReasonEl)
    }
    return DispatchFact.CompletedFailure(abortReason = abortReason)
}

private fun decodeContinuationFact(obj: JsonObject, pos: HistoryPosition): DispatchFact.ContinuationFact =
    when (val leaf = obj.requireString("type", pos)) {
        DispatchContinuationAcpLeafType -> DispatchFact.ContinuationFact.Acp(
            OpenAiJsonCodec.decodeFromJsonElement(Continuation.Acp.serializer(), obj),
        )
        DispatchContinuationInvalidLeafType -> DispatchFact.ContinuationFact.Invalid(
            OpenAiJsonCodec.decodeFromJsonElement(Continuation.Invalid.serializer(), obj),
        )
        DispatchContinuationResponsesLeafType ->
            DispatchFact.ContinuationFact.Other(DispatchFact.ContinuationFact.OtherProtocol.Responses)
        DispatchContinuationGeminiLeafType ->
            DispatchFact.ContinuationFact.Other(DispatchFact.ContinuationFact.OtherProtocol.Gemini)
        else -> error("Unexpected Continuation leaf type '$leaf' at $pos.")
    }

private fun decodeDispatchRequestDiagnostics(
    obj: JsonObject,
    pos: HistoryPosition,
): DispatchRequestDiagnostics? {
    if (!obj.requireBoolean("responses_present", pos)) return null
    check(obj.requireBoolean("responses_is_object", pos)) {
        "Malformed diagnostics.responses (expected JSON object) at $pos."
    }
    val logicalRequestId = obj.requireString("logical_request_id", pos)
    val providerId = obj.requireString("provider_id", pos)
    val startedAt = obj.requireString("started_at", pos)
    val outcome = obj.requireString("outcome", pos)
    val reason = obj.optionalString("reason", pos)
    val attemptCount = obj.requireInt("attempts_count", pos)
    require(attemptCount >= 0) {
        "Malformed diagnostics.responses.attempts (expected JSON array) at $pos."
    }
    return DispatchRequestDiagnostics(
        logicalRequestId = logicalRequestId,
        providerId = providerId,
        startedAt = startedAt,
        outcome = outcome,
        reason = reason,
        attemptCount = attemptCount,
    )
}

private fun JsonObject.requireString(key: String, pos: HistoryPosition): String {
    val primitive = get(key) as? JsonPrimitive
    if (primitive == null || !primitive.isString) {
        error("Missing or non-string field '$key' in narrow dispatch fact at $pos.")
    }
    return primitive.content
}

private fun JsonObject.optionalString(key: String, pos: HistoryPosition): String? {
    val element = get(key)
    if (element == null || element is JsonNull) return null
    val primitive = element as? JsonPrimitive
    if (primitive == null || !primitive.isString) {
        error("Non-string field '$key' in narrow dispatch fact at $pos.")
    }
    return primitive.content
}

private fun JsonObject.requireInt(key: String, pos: HistoryPosition): Int {
    val primitive = get(key) as? JsonPrimitive
    if (primitive == null || primitive.isString) {
        error("Missing or non-integer field '$key' in narrow dispatch fact at $pos.")
    }
    return primitive.intOrNull
        ?: error("Invalid integer field '$key' in narrow dispatch fact at $pos.")
}

private fun JsonObject.requireBoolean(key: String, pos: HistoryPosition): Boolean {
    val primitive = get(key) as? JsonPrimitive
    if (primitive == null || primitive.isString) {
        error("Missing or non-boolean field '$key' in narrow dispatch fact at $pos.")
    }
    return primitive.booleanOrNull
        ?: error("Invalid boolean field '$key' in narrow dispatch fact at $pos.")
}
