package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjectionLane
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionChange
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionChangeSet
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionJournalLimits
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.boundChangeSetForPersistence
import io.github.stream29.kodex.app.sessioncatalog.contract.owner
import io.github.stream29.kodex.eventbus.postgres.CollateCComparator
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Canonical `(scope, lane)` key for `projection_lane` and `projection_change` (§2.1, §2.3, §2.6).
 *
 * - Personal scopes encode as `"personal:<tenantUuid>:<ownerUserUuid>"` with `lane in 0..7`.
 * - Tenant resource scopes encode as `"tenant_resource:<tenantUuid>"` with `lane == 0`.
 * - Orders strictly by PostgreSQL `(scope COLLATE "C" ASC, lane ASC)` for deadlock-free lane locking.
 */
internal data class JournalKey(
    val scope: ProjectionScope,
    val lane: Int,
) : Comparable<JournalKey> {
    init {
        when (scope) {
            is ProjectionScope.Personal -> require(lane in 0 until ProjectionJournalLimits.PERSONAL_LANE_COUNT) {
                "Personal projection lane must be in 0 until ${ProjectionJournalLimits.PERSONAL_LANE_COUNT}, got $lane."
            }
            is ProjectionScope.TenantResource -> require(lane == RESOURCE_LANE) {
                "TenantResource projection lane must be $RESOURCE_LANE, got $lane."
            }
        }
    }

    /** Canonical non-nullable `COLLATE "C"` value stored in `projection_lane.scope` and `projection_change.scope`. */
    val sqlScope: String = formatSqlScope(scope)

    /** Exact value stored in `projection_lane.scope_kind` (`"personal"` or `"tenant_resource"`). */
    val scopeKind: String
        get() = when (scope) {
            is ProjectionScope.Personal -> PERSONAL_SCOPE_KIND
            is ProjectionScope.TenantResource -> TENANT_RESOURCE_SCOPE_KIND
        }

    val tenantId: TenantId
        get() = scope.tenantId

    val ownerUserId: UserId?
        get() = (scope as? ProjectionScope.Personal)?.owner?.ownerUserId

    val personalLaneOrNull: AgentProjectionLane?
        get() = if (scope is ProjectionScope.Personal) AgentProjectionLane(lane) else null

    override fun compareTo(other: JournalKey): Int {
        val scopeOrder = CollateCComparator.compare(sqlScope, other.sqlScope)
        return if (scopeOrder != 0) scopeOrder else lane.compareTo(other.lane)
    }

    companion object {
        const val RESOURCE_LANE: Int = 0
        const val PERSONAL_SCOPE_KIND: String = "personal"
        const val TENANT_RESOURCE_SCOPE_KIND: String = "tenant_resource"

        private const val PERSONAL_SCOPE_PREFIX: String = "$PERSONAL_SCOPE_KIND:"
        private const val TENANT_RESOURCE_SCOPE_PREFIX: String = "$TENANT_RESOURCE_SCOPE_KIND:"

        /** Canonical `(scope COLLATE "C" ASC, lane ASC)` comparator matching `projection_lane_pkey`. */
        val SqlOrder: Comparator<JournalKey> = Comparator { first, second -> first.compareTo(second) }

        fun personal(owner: ProjectionOwner, lane: AgentProjectionLane): JournalKey =
            JournalKey(scope = ProjectionScope.Personal(owner), lane = lane.index)

        fun personal(owner: ProjectionOwner, rootAgentId: AgentId): JournalKey =
            personal(owner = owner, lane = AgentProjectionLane.forRootAgent(rootAgentId))

        fun forIdentity(identity: AgentIdentity): JournalKey =
            personal(owner = identity.owner, lane = AgentProjectionLane.forIdentity(identity))

        fun forSchedule(identity: ScheduleIdentity): JournalKey =
            personal(owner = identity.owner, lane = identity.lane)

        fun tenantResource(tenantId: TenantId): JournalKey =
            JournalKey(scope = ProjectionScope.TenantResource(tenantId), lane = RESOURCE_LANE)

        /**
         * Resolves the deterministic [JournalKey] for any lane-bound [ProjectionChange], or `null`
         * for a personal [ProjectionChange.ScopeResyncRequired] whose target personal lane (`0..7`)
         * must be specified explicitly by the caller.
         */
        fun forChangeOrNull(change: ProjectionChange): JournalKey? = when (change) {
            is ProjectionChange.AgentUpsert -> forIdentity(change.identity)
            is ProjectionChange.AgentRemoved -> forIdentity(change.identity)
            is ProjectionChange.TreeRemoved -> personal(change.owner, change.rootAgentId)
            is ProjectionChange.ScheduleUpsert -> forSchedule(change.identity)
            is ProjectionChange.ScheduleRemoved -> forSchedule(change.identity)
            is ProjectionChange.TurnBindingChanged -> forIdentity(change.identity)
            is ProjectionChange.ResourceChanged -> tenantResource(change.affectedVisibility.tenantId)
            is ProjectionChange.ScopeResyncRequired -> when (val targetScope = change.scope) {
                is ProjectionScope.TenantResource -> tenantResource(targetScope.tenantId)
                is ProjectionScope.Personal -> null
            }
        }

        /** Formats the exact SQL `scope` string enforced by `projection_lane_scope_shape_check`. */
        fun formatSqlScope(scope: ProjectionScope): String = when (scope) {
            is ProjectionScope.Personal -> "$PERSONAL_SCOPE_PREFIX${scope.owner.tenantId.value}:${scope.owner.ownerUserId.value}"
            is ProjectionScope.TenantResource -> "$TENANT_RESOURCE_SCOPE_PREFIX${scope.tenantId.value}"
        }

        /**
         * Strictly parses a raw SQL `projection_lane.scope` / `projection_change.scope` value
         * without trimming, case folding, or echoing arbitrary untrusted text in errors.
         */
        fun parseSqlScope(rawScope: String): ProjectionScope {
            require(rawScope.isNotEmpty() && '\u0000' !in rawScope) {
                "Projection SQL scope must be non-empty and must not contain NUL."
            }
            val parsed = when {
                rawScope.startsWith(PERSONAL_SCOPE_PREFIX) -> {
                    val remainder = rawScope.substring(PERSONAL_SCOPE_PREFIX.length)
                    val separatorIndex = remainder.indexOf(':')
                    require(separatorIndex > 0 && remainder.indexOf(':', startIndex = separatorIndex + 1) == -1) {
                        "Malformed personal projection SQL scope."
                    }
                    val tenantId = try {
                        TenantId(remainder.substring(0, separatorIndex))
                    } catch (_: IllegalArgumentException) {
                        throw IllegalArgumentException("Malformed personal projection SQL scope tenant ID.")
                    }
                    val ownerUserId = try {
                        UserId(remainder.substring(separatorIndex + 1))
                    } catch (_: IllegalArgumentException) {
                        throw IllegalArgumentException("Malformed personal projection SQL scope owner user ID.")
                    }
                    ProjectionScope.Personal(ProjectionOwner(tenantId = tenantId, ownerUserId = ownerUserId))
                }
                rawScope.startsWith(TENANT_RESOURCE_SCOPE_PREFIX) -> {
                    val tenantRaw = rawScope.substring(TENANT_RESOURCE_SCOPE_PREFIX.length)
                    require(':' !in tenantRaw) {
                        "Malformed tenant_resource projection SQL scope."
                    }
                    val tenantId = try {
                        TenantId(tenantRaw)
                    } catch (_: IllegalArgumentException) {
                        throw IllegalArgumentException("Malformed tenant_resource projection SQL scope tenant ID.")
                    }
                    ProjectionScope.TenantResource(tenantId = tenantId)
                }
                else -> throw IllegalArgumentException("Unknown projection SQL scope prefix.")
            }
            require(formatSqlScope(parsed) == rawScope) {
                "Projection SQL scope is not in canonical form."
            }
            return parsed
        }

        /** Parses and validates a raw `(scope, lane)` database row pair into a canonical [JournalKey]. */
        fun fromSqlRow(rawScope: String, lane: Int): JournalKey =
            JournalKey(scope = parseSqlScope(rawScope), lane = lane)
    }
}

/**
 * Fail-closed corruption signal raised by [JournalCodec.decode] without embedding raw JSON payloads,
 * session titles, filesystem paths, or schedule message bodies in its message or cause chain.
 *
 * Extends [SerializationException] (which extends [IllegalArgumentException]) so readers catching
 * either exception type fail closed to explicit Resync.
 */
internal class ProjectionJournalCorruptionException(
    message: String,
) : SerializationException(message)

private val ProjectionJournalJson: Json = Json {
    encodeDefaults = true
    explicitNulls = false
    ignoreUnknownKeys = false
    isLenient = false
    coerceInputValues = false
    allowSpecialFloatingPointValues = false
    allowStructuredMapKeys = false
}

/**
 * Strict model-backed codec for `projection_change.change_set` (§2.1, §2.2, §2.6).
 *
 * - Validates non-emptiness, scope/lane/type compatibility, and root affinity (`rootAgentId % 8`)
 *   on both write and read paths.
 * - Enforces the 16 KiB UTF-8 byte ceiling ([ProjectionJournalLimits.MAX_CHANGE_SET_BYTES]):
 *   oversized write payloads are replaced atomically via [boundChangeSetForPersistence] with a
 *   sole [ProjectionChange.ScopeResyncRequired] marker rather than truncating or dropping facts.
 * - Fails closed with [ProjectionJournalCorruptionException] on any empty, NUL-bearing, oversized,
 *   malformed, unknown-key, invariant-violating, or key-mismatched stored payload.
 * - Never logs or embeds sensitive domain fields in exception messages.
 */
internal object JournalCodec {
    const val MAX_CHANGE_SET_BYTES: Int = ProjectionJournalLimits.MAX_CHANGE_SET_BYTES

    /**
     * Encodes [set] for persistence under [key].
     *
     * @throws IllegalArgumentException if [set] does not belong to [key] (scope, lane, root
     *   affinity, or change variant mismatch).
     */
    fun encode(key: JournalKey, set: ProjectionChangeSet): String {
        mismatchReasonOrNull(key, set)?.let { reason ->
            throw IllegalArgumentException(
                "ProjectionChangeSet does not match JournalKey(scopeKind=${key.scopeKind}, lane=${key.lane}): $reason.",
            )
        }
        val encoded = ProjectionJournalJson.encodeToString(ProjectionChangeSet.serializer(), set)
        val encodedBytes = encoded.encodeToByteArray().size
        check(encodedBytes >= 1 && '\u0000' !in encoded) {
            "Encoded projection change_set for scopeKind=${key.scopeKind} lane=${key.lane} is empty or contains NUL."
        }
        val bounded = boundChangeSetForPersistence(
            changeSet = set,
            encodedByteSize = encodedBytes,
            maxBytes = MAX_CHANGE_SET_BYTES,
        )
        if (bounded === set) {
            check(encodedBytes <= MAX_CHANGE_SET_BYTES) {
                "Encoded projection resync marker for scopeKind=${key.scopeKind} lane=${key.lane} exceeded $MAX_CHANGE_SET_BYTES UTF-8 bytes ($encodedBytes)."
            }
            return encoded
        }
        val resyncEncoded = ProjectionJournalJson.encodeToString(ProjectionChangeSet.serializer(), bounded)
        val resyncBytes = resyncEncoded.encodeToByteArray().size
        check(resyncBytes in 1..MAX_CHANGE_SET_BYTES && '\u0000' !in resyncEncoded) {
            "Encoded overflow ScopeResyncRequired for scopeKind=${key.scopeKind} lane=${key.lane} violated size/NUL bounds ($resyncBytes bytes)."
        }
        return resyncEncoded
    }

    /**
     * Strictly decodes a persisted `projection_change.change_set` payload read from [key].
     *
     * @throws ProjectionJournalCorruptionException if [text] is empty/blank, contains NUL, exceeds
     *   16 KiB UTF-8 bytes, fails strict JSON/model deserialization, or violates [key] scope,
     *   change-variant type, or root-lane affinity invariants.
     */
    fun decode(key: JournalKey, text: String): ProjectionChangeSet {
        if (text.isBlank()) {
            throw ProjectionJournalCorruptionException(
                "Corrupt projection journal payload (scopeKind=${key.scopeKind}, lane=${key.lane}): blank or empty.",
            )
        }
        if ('\u0000' in text) {
            throw ProjectionJournalCorruptionException(
                "Corrupt projection journal payload (scopeKind=${key.scopeKind}, lane=${key.lane}): contains NUL.",
            )
        }
        val byteSize = text.encodeToByteArray().size
        if (byteSize !in 1..MAX_CHANGE_SET_BYTES) {
            throw ProjectionJournalCorruptionException(
                "Corrupt projection journal payload (scopeKind=${key.scopeKind}, lane=${key.lane}): UTF-8 size $byteSize outside 1..$MAX_CHANGE_SET_BYTES.",
            )
        }
        val decoded = try {
            ProjectionJournalJson.decodeFromString(ProjectionChangeSet.serializer(), text)
        } catch (failure: SerializationException) {
            throw ProjectionJournalCorruptionException(
                "Corrupt projection journal JSON (scopeKind=${key.scopeKind}, lane=${key.lane}, bytes=$byteSize, error=${failure::class.simpleName}).",
            )
        } catch (failure: IllegalArgumentException) {
            throw ProjectionJournalCorruptionException(
                "Corrupt projection journal model invariant (scopeKind=${key.scopeKind}, lane=${key.lane}, bytes=$byteSize, error=${failure::class.simpleName}).",
            )
        }
        mismatchReasonOrNull(key, decoded)?.let { reason ->
            throw ProjectionJournalCorruptionException(
                "Corrupt projection journal payload (scopeKind=${key.scopeKind}, lane=${key.lane}): $reason.",
            )
        }
        return decoded
    }

    private fun mismatchReasonOrNull(key: JournalKey, set: ProjectionChangeSet): String? {
        if (set.changes.isEmpty()) return "change_set is empty"
        val hasResync = set.changes.any { it is ProjectionChange.ScopeResyncRequired }
        if (hasResync && set.changes.size != 1) {
            return "ScopeResyncRequired must be the sole entry in change_set"
        }
        when (val keyScope = key.scope) {
            is ProjectionScope.Personal -> {
                val expectedLane = AgentProjectionLane(key.lane)
                for (change in set.changes) {
                    when (change) {
                        is ProjectionChange.AgentUpsert -> {
                            if (change.identity.owner != keyScope.owner) return "AgentUpsert owner mismatch"
                            if (change.durable.identity != change.identity) return "AgentUpsert durable identity mismatch"
                            if (change.lane != expectedLane) {
                                return "AgentUpsert root lane ${change.lane.index} != ${key.lane}"
                            }
                        }
                        is ProjectionChange.AgentRemoved -> {
                            if (change.identity.owner != keyScope.owner) return "AgentRemoved owner mismatch"
                            if (change.lane != expectedLane) {
                                return "AgentRemoved root lane ${change.lane.index} != ${key.lane}"
                            }
                        }
                        is ProjectionChange.TreeRemoved -> {
                            if (change.owner != keyScope.owner) return "TreeRemoved owner mismatch"
                            if (change.lane != expectedLane) {
                                return "TreeRemoved root lane ${change.lane.index} != ${key.lane}"
                            }
                        }
                        is ProjectionChange.ScheduleUpsert -> {
                            if (change.identity.owner != keyScope.owner) return "ScheduleUpsert owner mismatch"
                            if (change.identity.scheduleId != change.projection.scheduleId) {
                                return "ScheduleUpsert scheduleId mismatch"
                            }
                            if (change.identity.rootAgentId != change.projection.rootAgentId) {
                                return "ScheduleUpsert rootAgentId mismatch"
                            }
                            if (change.lane != expectedLane) {
                                return "ScheduleUpsert root lane ${change.lane.index} != ${key.lane}"
                            }
                        }
                        is ProjectionChange.ScheduleRemoved -> {
                            if (change.identity.owner != keyScope.owner) return "ScheduleRemoved owner mismatch"
                            if (change.previousIndexFacts.rootAgentId != change.identity.rootAgentId) {
                                return "ScheduleRemoved previousIndexFacts rootAgentId mismatch"
                            }
                            if (change.lane != expectedLane) {
                                return "ScheduleRemoved root lane ${change.lane.index} != ${key.lane}"
                            }
                        }
                        is ProjectionChange.TurnBindingChanged -> {
                            if (change.identity.owner != keyScope.owner) return "TurnBindingChanged owner mismatch"
                            if (change.lane != expectedLane) {
                                return "TurnBindingChanged root lane ${change.lane.index} != ${key.lane}"
                            }
                        }
                        is ProjectionChange.ScopeResyncRequired -> {
                            if (change.scope != keyScope) return "ScopeResyncRequired scope mismatch"
                        }
                        is ProjectionChange.ResourceChanged -> {
                            return "ResourceChanged is not permitted in a personal lane"
                        }
                    }
                    if (change.scope != keyScope) return "change scope does not match personal key scope"
                }
            }
            is ProjectionScope.TenantResource -> {
                if (key.lane != JournalKey.RESOURCE_LANE) {
                    return "tenant_resource lane must be ${JournalKey.RESOURCE_LANE}, got ${key.lane}"
                }
                for (change in set.changes) {
                    when (change) {
                        is ProjectionChange.ResourceChanged -> {
                            if (change.affectedVisibility.tenantId != keyScope.tenantId) {
                                return "ResourceChanged tenantId mismatch"
                            }
                        }
                        is ProjectionChange.ScopeResyncRequired -> {
                            if (change.scope != keyScope) return "ScopeResyncRequired scope mismatch"
                        }
                        is ProjectionChange.AgentUpsert,
                        is ProjectionChange.AgentRemoved,
                        is ProjectionChange.TreeRemoved,
                        is ProjectionChange.ScheduleUpsert,
                        is ProjectionChange.ScheduleRemoved,
                        is ProjectionChange.TurnBindingChanged,
                        -> return "${change::class.simpleName} is not permitted in a tenant_resource lane"
                    }
                    if (change.scope != keyScope) return "change scope does not match tenant_resource key scope"
                }
            }
        }
        if (set.scope != key.scope) return "change_set scope does not match key scope"
        return null
    }
}
