package io.github.stream29.kodex.eventbus.postgres

import io.github.stream29.kodex.scheduler.postgres.hintKeyAfterCommit
import io.github.stream29.kodex.scheduler.postgres.hintAfterCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.sanitizePostgresText
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventing.router.DirectWakeup
import io.github.stream29.kodex.eventing.router.emissionWakeups
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.originalAgentCaller
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Arrays
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant

/** Bytewise UTF-8 comparator matching PostgreSQL `COLLATE "C"` ordering. */
public val CollateCComparator: Comparator<String> = Comparator { a, b ->
    Arrays.compareUnsigned(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}

private const val LIVE_OCCURRENCE = "deadline > pg_catalog.statement_timestamp()"

// An agent address must belong to the emitter's tenant even when the event row is new.
// Deletion settles events before the owner and its agents are removed.
private const val EMISSION_ADDRESS = """
    SELECT address.id, address.tenant FROM (VALUES (?::text, ?::text, ?::integer)) AS address(id, tenant, source_id)
    WHERE address.source_id IS NULL OR EXISTS (
        SELECT 1 FROM agents a WHERE a.agent_id = address.source_id AND a.tenant_id = address.tenant
    )"""

/** The caller owns the transaction, including notification and relay writes. */
public class PostgresEventLedger(
    private val tx: JdbcTransaction,
    tenantId: TenantId? = null,
    private val recipient: UserContext? = null,
) : EventLedger {
    private val jdbc = tx.connection.connection as Connection
    private val tenant = currentUserOrNull()?.tenantId?.also {
        require(tenantId == null || tenantId == it) { "Event tenant does not match the caller." }
    } ?: tenantId
    private val tenantId: TenantId get() = checkNotNull(tenant) { "Missing event tenant." }
    // A long-running Turn can outlive its owner's role. Only refresh the execution user's
    // role; external observations must keep the original caller and fail on a role change.
    private fun observer(): UserContext {
        val observer = recipient ?: originalAgentCaller()
        check(observer.tenantId == tenantId && (recipient == null || observer.userId == currentUser().userId))
        return observer
    }

    private fun ResultSet.event(eventId: String): PendingEvent {
        val ids = getArray(1)
        val listeners = try { (ids.array as Array<*>).map { AgentId(it as Int) } } finally { ids.free() }
        return event(eventId, listeners)
    }

    private fun ResultSet.event(eventId: String, listeners: List<AgentId>): PendingEvent =
        PendingEvent(
            eventId, listeners,
            getString(2)?.let { DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), it) },
            getObject(3, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
        )

    override fun read(eventId: String): PendingEvent? = jdbc.prepareStatement(
        """SELECT listeners, payload, deadline FROM pending_events p
           JOIN ($VISIBLE_EVENT_SOURCES) v ON p.event_id = v.id AND p.tenant_id = v.tenant_id
           WHERE payload IS NULL OR $LIVE_OCCURRENCE""",
    ).use { stmt ->
        if (!stmt.bindEventSources(listOf(eventId), observer())) return null
        stmt.executeQuery().use { if (it.next()) it.event(eventId) else null }
    }

    /** Read retained facts without loading listeners or locking event rows. */
    public fun readOccurred(eventIds: Collection<String>): Map<String, PendingEvent> {
        if (eventIds.isEmpty()) return emptyMap()
        return jdbc.prepareStatement(
            """SELECT event_id, payload, deadline FROM pending_events p
               JOIN ($VISIBLE_EVENT_SOURCES) v ON p.event_id = v.id AND p.tenant_id = v.tenant_id
               WHERE payload IS NOT NULL AND $LIVE_OCCURRENCE""",
        ).use { stmt ->
            if (!stmt.bindEventSources(eventIds, observer())) return emptyMap()
            stmt.executeQuery().use { rows ->
                buildMap {
                    while (rows.next()) {
                        val id = rows.getString(1)
                        put(id, rows.event(id, emptyList()))
                    }
                }
            }
        }
    }

    /** Null means a confirmed registration. A rejected INSERT must never park a waiter. */
    override fun listen(eventId: String, agentId: AgentId): PendingEvent? = jdbc.prepareStatement(
        """INSERT INTO pending_events AS p(event_id, tenant_id, terminal_environment_id, listeners, updated_at)
           SELECT v.id, a.tenant_id, v.environment_id, ARRAY[a.agent_id], pg_catalog.statement_timestamp()
           FROM ($VISIBLE_EVENT_SOURCES) v
           JOIN agents a ON a.tenant_id = v.tenant_id AND (a.owner_user_id = v.user_id OR v.tenant_scope)
           JOIN users u ON (u.user_id, u.tenant_id) = (a.owner_user_id, a.tenant_id)
           WHERE a.agent_id = ? AND u.deleting_at IS NULL
           ON CONFLICT (event_id) DO UPDATE SET
             listeners = CASE
               WHEN p.payload IS NULL AND NOT p.listeners @> excluded.listeners THEN p.listeners || excluded.listeners
               WHEN p.deadline <= excluded.updated_at THEN excluded.listeners
               ELSE p.listeners END,
             payload = CASE WHEN p.deadline <= excluded.updated_at THEN NULL ELSE p.payload END,
             deadline = CASE WHEN p.deadline <= excluded.updated_at THEN NULL ELSE p.deadline END,
             updated_at = CASE WHEN p.deadline > excluded.updated_at THEN p.updated_at ELSE excluded.updated_at END
           WHERE p.tenant_id = excluded.tenant_id AND p.terminal_environment_id IS NOT DISTINCT FROM excluded.terminal_environment_id
           RETURNING payload, deadline""",
    ).use { stmt ->
        if (!stmt.bindEventSources(listOf(eventId), observer())) throw DynamicEventException(DynamicEventErrorCode.NotFound, "Event unavailable.")
        stmt.setInt(7, agentId.value)
        stmt.executeQuery().use { rows ->
            if (!rows.next()) throw DynamicEventException(DynamicEventErrorCode.NotFound, "Event unavailable.")
            val payload = rows.getString(1)?.let { DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), it) }
                ?: return null
            val deadline = checkNotNull(rows.getObject(2, OffsetDateTime::class.java)) {
                "Occurred pending_events row $eventId is missing deadline."
            }.toInstant().toKotlinInstant()
            PendingEvent(eventId, emptyList(), payload, deadline)
        }
    }

    override fun unlisten(eventId: String, agentId: AgentId) {
        jdbc.prepareStatement(
            """UPDATE pending_events SET listeners = array_remove(listeners, ?), updated_at = pg_catalog.statement_timestamp()
               WHERE event_id = ? AND payload IS NULL AND ? = ANY(listeners) AND tenant_id = ?""",
        ).use {
            it.setInt(1, agentId.value)
            it.setString(2, eventId)
            it.setInt(3, agentId.value)
            it.setString(4, tenantId.value)
            it.executeUpdate()
        }
    }

    /**
     * Level 4 emission only: acquires the row lock on [eventId], persists [payload], records a post-commit hint,
     * and returns the Level 5 wakeups sorted by `agentId` ascending (or `null` if skipped by guard).
     */
    public fun recordEmission(
        eventId: String,
        payload: DynamicEventRecordPayload,
        now: Instant,
    ): List<DirectWakeup>? {
        return withNormalized(payload) { encoded, stored, completionSourceId ->
            // The upsert locks both a pre-existing subscription and a newly created address through commit.
            val pending = jdbc.prepareStatement(
                """INSERT INTO pending_events AS p(event_id, tenant_id) $EMISSION_ADDRESS
                   ON CONFLICT (event_id) DO UPDATE SET updated_at = pg_catalog.statement_timestamp()
                   WHERE p.tenant_id = excluded.tenant_id AND (p.payload IS NULL
                      OR (?::text IS NOT NULL AND p.payload->'body'->>'source_event_id' IS DISTINCT FROM ?::text))
                   RETURNING listeners, payload, deadline""",
            ).use { stmt ->
                stmt.setString(1, eventId)
                stmt.setString(2, tenantId.value)
                stmt.setObject(3, parseDynamicEventId(eventId).sourceAgent()?.value)
                stmt.setString(4, completionSourceId)
                stmt.setString(5, completionSourceId)
                stmt.executeQuery().use { if (!it.next()) null else it.event(eventId) }
            } ?: return null
            writeEmission(pending, encoded.toString(), stored, now)
        }
    }

    /**
     * Locks [eventId] in `pending_events` at its `COLLATE "C"` ascending position without modifying
     * `updated_at`, returning the locked row snapshot for a subsequent [finishEmission] in the same tx.
     */
    public fun lockRowForEmission(eventId: String): PendingEvent = jdbc.prepareStatement(
        """INSERT INTO pending_events AS p(event_id, tenant_id) $EMISSION_ADDRESS
           ON CONFLICT (event_id) DO UPDATE SET updated_at = p.updated_at
           WHERE p.tenant_id = excluded.tenant_id
           RETURNING listeners, payload, deadline""",
    ).use { stmt ->
        stmt.setString(1, eventId)
        stmt.setString(2, tenantId.value)
        stmt.setObject(3, parseDynamicEventId(eventId).sourceAgent()?.value)
        stmt.executeQuery().use { rows ->
            if (!rows.next()) throw DynamicEventException(DynamicEventErrorCode.NotFound, "Event unavailable.")
            rows.event(eventId)
        }
    }

    /**
     * Completes a Level 4 emission for a row previously locked via [lockRowForEmission], applying
     * the same idempotency guard as [recordEmission] and returning Level 5 wakeups sorted by `agentId`.
     */
    public fun finishEmission(
        lockedPending: PendingEvent,
        payload: DynamicEventRecordPayload,
        now: Instant,
    ): List<DirectWakeup>? {
        return withNormalized(payload) { encoded, stored, completionSourceId ->
            if (lockedPending.payload != null) {
                val existingSourceId = (lockedPending.payload?.body as? DynamicEventBody.SubagentCompleted)?.sourceEventId
                if (completionSourceId == null || existingSourceId == completionSourceId) return null
            }
            writeEmission(lockedPending, encoded.toString(), stored, now)
        }
    }

    private fun writeEmission(
        pending: PendingEvent,
        encodedJson: String,
        stored: DynamicEventRecordPayload,
        now: Instant,
    ): List<DirectWakeup> {
        val eventId = pending.eventId
        val occurredAt = now.normalizeToPostgresMicros()
        val deadline = (occurredAt + DefaultOccurredEventRetention).normalizeToPostgresMicros()
        jdbc.prepareStatement(
            """UPDATE pending_events SET payload = ?::jsonb, listeners = '{}',
               deadline = ?::timestamptz, updated_at = pg_catalog.statement_timestamp() WHERE event_id = ? AND tenant_id = ?""",
        ).use {
            it.setString(1, encodedJson)
            it.setObject(2, deadline.toJavaInstant().atOffset(ZoneOffset.UTC))
            it.setString(3, eventId)
            it.setString(4, tenantId.value)
            check(it.executeUpdate() == 1)
        }
        tx.hintKeyAfterCommit { pendingEventKey(tenantId, eventId) }
        return PendingEvent(eventId, payload = stored, deadline = deadline)
            .emissionWakeups(pending.listeners)
    }

    private fun enqueueAll(wakeups: List<DirectWakeup>) {
        for (wakeup in wakeups) {
            enqueueDirectWakeup(wakeup.agentId, wakeup.command, wakeup.createdAt)
        }
    }

    override fun emit(eventId: String, payload: DynamicEventRecordPayload, now: Instant): Boolean {
        val wakeups = recordEmission(eventId, payload, now) ?: return false
        enqueueAll(wakeups)
        return true
    }

    /**
     * Emits ownerless `TargetDeleted` for [targets] in input order within the same transaction
     * where every pending target row is already locked in ascending `COLLATE "C"` order with its
     * settled listener snapshot. Returns immediately for an empty list; otherwise normalizes once
     * for this call and aborts the whole transaction if any snapshot violates the pending,
     * non-empty listener precondition or fails the emission update.
     */
    public fun emitTargetDeleted(targets: List<PendingEvent>, now: Instant) {
        if (targets.isEmpty()) return
        withNormalized(DynamicEventRecordPayload(body = DynamicEventBody.TargetDeleted)) { encoded, stored, _ ->
            val encodedJson = encoded.toString()
            for (pending in targets) {
                check(pending.payload == null && pending.listeners.isNotEmpty()) {
                    "TargetDeleted requires a pending row with listeners: ${pending.eventId}."
                }
                enqueueAll(writeEmission(pending, encodedJson, stored, now))
            }
        }
    }

    override fun resetCompletion(agentId: AgentId) {
        jdbc.prepareStatement("DELETE FROM pending_events WHERE event_id = ? AND tenant_id = ? AND payload IS NOT NULL").use {
            it.setString(1, DynamicEventId.Completed(agentId).encode())
            it.setString(2, tenantId.value)
            it.executeUpdate()
        }
    }

    override fun gc(now: Instant): Int = jdbc.prepareStatement(
        """WITH victims AS (
               SELECT event_id
               FROM pending_events
               WHERE (tenant_id = ? OR ?::text IS NULL) AND (
                   (payload IS NOT NULL AND deadline <= ?)
                   OR (payload IS NULL AND listeners = '{}'::integer[]
                       AND ((terminal_environment_id IS NULL AND event_id NOT LIKE 'terminal:cli:%') OR updated_at <= ?))
               )
               ORDER BY event_id COLLATE "C" ASC
               FOR UPDATE SKIP LOCKED
           )
           DELETE FROM pending_events p
           USING victims v
           WHERE p.event_id = v.event_id""",
    ).use {
        it.setString(1, tenant?.value)
        it.setString(2, tenant?.value)
        it.setObject(3, now.normalizeToPostgresMicros().toJavaInstant().atOffset(ZoneOffset.UTC))
        it.setObject(4, (now - DefaultOccurredEventRetention).normalizeToPostgresMicros().toJavaInstant().atOffset(ZoneOffset.UTC))
        it.executeUpdate()
    }

    override fun enqueueDirectWakeup(agentId: AgentId, command: TurnControl, createdAt: Instant?) {
        // Never trust a frozen listener array to authorize delivery.
        jdbc.prepareStatement(
            """INSERT INTO pg_wakeup_outbox(agent_id, command_id, payload_json, created_at)
               SELECT a.agent_id, ?, ?, COALESCE(?::timestamptz, statement_timestamp())
               FROM agents a JOIN users u ON (u.user_id, u.tenant_id) = (a.owner_user_id, a.tenant_id)
               WHERE a.agent_id = ? AND a.tenant_id = ? AND u.deleting_at IS NULL
               ON CONFLICT (agent_id, command_id) DO NOTHING""",
        ).use {
            it.setString(1, command.commandId)
            it.setString(2, TurnControlJson.encodeToString(TurnControl.serializer(), command))
            it.setObject(3, createdAt?.toJavaInstant()?.atOffset(ZoneOffset.UTC))
            it.setInt(4, agentId.value)
            it.setString(5, tenantId.value)
            if (it.executeUpdate() == 1) tx.hintAfterCommit(OutboxReady)
        }
    }
}

private inline fun <R> withNormalized(
    payload: DynamicEventRecordPayload,
    block: (encoded: JsonElement, stored: DynamicEventRecordPayload, completionSourceId: String?) -> R,
): R {
    val encoded = DynamicEventJson.encodeToJsonElement(DynamicEventRecordPayload.serializer(), payload).cleanText()
    val stored = DynamicEventJson.decodeFromJsonElement(DynamicEventRecordPayload.serializer(), encoded)
    val completionSourceId = (stored.body as? DynamicEventBody.SubagentCompleted)?.sourceEventId?.takeIf(String::isNotBlank)
    return block(encoded, stored, completionSourceId)
}

private fun JsonElement.cleanText(): JsonElement = when (this) {
    is JsonPrimitive -> if (isString) JsonPrimitive(content.sanitizePostgresText()) else this
    is JsonArray -> JsonArray(map { it.cleanText() })
    is JsonObject -> JsonObject(entries.associate { it.key.sanitizePostgresText() to it.value.cleanText() })
}
