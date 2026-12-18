package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Catalog discriminator shared by persistence and CLI filters. */
public enum class AgentSessionType(public val wireName: String) {
    Subagent("Subagent"),
    Active("Root.Active"),
    Scheduled("Root.Scheduled"),
    Archived("Root.Archived");

    public fun rootLifecycle(archivedAt: Instant?): SessionLifecycle = when (this) {
        Active -> SessionLifecycle.Active
        Scheduled -> SessionLifecycle.Scheduled
        Archived -> SessionLifecycle.Archived(checkNotNull(archivedAt))
        Subagent -> error("A subagent has no root lifecycle")
    }

    public companion object {
        public fun fromWireName(wireName: String): AgentSessionType = entries.first { it.wireName == wireName }

        public fun fromLifecycle(lifecycle: SessionLifecycle?): AgentSessionType = when (lifecycle) {
            null -> Subagent
            SessionLifecycle.Active -> Active
            SessionLifecycle.Scheduled -> Scheduled
            is SessionLifecycle.Archived -> Archived
        }
    }
}

/**
 * Mutually exclusive root-session lifecycle partition key (`Active | Scheduled | Archived`).
 *
 * Groups catalog partitions strictly by lifecycle category, never by archive timestamp.
 */
@Serializable
public enum class SessionLifecycleKind(public val wireName: String) {
    @SerialName("active")
    Active("active"),

    @SerialName("scheduled")
    Scheduled("scheduled"),

    @SerialName("archived")
    Archived("archived");

    public companion object {
        private val byWireName: Map<String, SessionLifecycleKind> =
            entries.associateBy { it.wireName }

        public fun fromWireName(wireName: String): SessionLifecycleKind =
            byWireName[wireName] ?: throw IllegalArgumentException("Unknown SessionLifecycleKind wireName: $wireName")
    }
}

/**
 * Mutually exclusive root-session lifecycle state (`Active | Scheduled | Archived(at)`).
 *
 * Orthogonal to [AgentCompletionOutcome]. Storage transactions maintain the strong invariant
 * `Archived => schedules = empty`.
 */
@Serializable
public sealed interface SessionLifecycle {
    public val kind: SessionLifecycleKind
    public val isActive: Boolean get() = this === Active
    public val isScheduled: Boolean get() = this === Scheduled
    public val isArchived: Boolean get() = this is Archived

    /** Read-only archive timestamp present iff this lifecycle is [Archived]. */
    public val archivedAt: Instant? get() = (this as? Archived)?.at

    @Serializable
    @SerialName("active")
    public data object Active : SessionLifecycle {
        override val kind: SessionLifecycleKind get() = SessionLifecycleKind.Active
    }

    @Serializable
    @SerialName("scheduled")
    public data object Scheduled : SessionLifecycle {
        override val kind: SessionLifecycleKind get() = SessionLifecycleKind.Scheduled
    }

    @Serializable
    @SerialName("archived")
    public data class Archived(public val at: Instant) : SessionLifecycle {
        override val kind: SessionLifecycleKind get() = SessionLifecycleKind.Archived
    }

    public companion object {
        /**
         * Derives the exact lifecycle state from durable storage facts while enforcing
         * `archivedAt != null => !hasSchedule`.
         */
        public fun fromFacts(archivedAt: Instant?, hasSchedule: Boolean): SessionLifecycle = when {
            archivedAt != null -> {
                require(!hasSchedule) { "Archived session cannot have active schedules." }
                Archived(archivedAt)
            }

            hasSchedule -> Scheduled
            else -> Active
        }
    }
}
