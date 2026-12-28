package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.scheduler.postgres.ScheduleCatalogHintPrefix
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat

/**
 * Compact internal routing keys for the independent `catalog` topic of [io.github.stream29.kodex.scheduler.postgres.CommitHints].
 * Carries only IDs, kind tags, and SHA-256 owner digests—never names, paths, or history payloads.
 */
public object CatalogHintKeys {
    public fun ownerDigest(value: String): String =
        HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()),
        ).take(24)

    public fun lifecycleCode(kind: SessionLifecycleKind): Char = when (kind) {
        SessionLifecycleKind.Active -> 'a'
        SessionLifecycleKind.Scheduled -> 's'
        SessionLifecycleKind.Archived -> 'r'
    }

    public fun lifecycleCode(sessionType: AgentSessionType): Char? = when (sessionType) {
        AgentSessionType.Active -> 'a'
        AgentSessionType.Scheduled -> 's'
        AgentSessionType.Archived -> 'r'
        AgentSessionType.Subagent -> null
    }

    public fun decodeLifecycleCode(code: Char): SessionLifecycleKind? = when (code) {
        'a' -> SessionLifecycleKind.Active
        's' -> SessionLifecycleKind.Scheduled
        'r' -> SessionLifecycleKind.Archived
        else -> null
    }

    public fun agentHistory(agentId: AgentId): String = "h:${agentId.value}"
    public fun agentName(agentId: AgentId): String = "n:${agentId.value}"
    public fun agentWorkspace(agentId: AgentId): String = "w:${agentId.value}"
    public fun turnAgent(agentId: AgentId): String = "t:${agentId.value}"

    /** `fromCode` / `toCode` use `a`/`s`/`r` for lifecycles or `d` for created/absent. */
    public fun rootLifecycle(rootId: AgentId, fromCode: Char, toCode: Char): String =
        "r:${rootId.value}:$fromCode$toCode"

    public fun schedule(scheduleId: Long): String = "$ScheduleCatalogHintPrefix$scheduleId"

    public fun acpConfig(configId: String): String =
        "acp:${Base64.getUrlEncoder().withoutPadding().encodeToString(configId.encodeToByteArray())}"

    public fun acpScope(tenantId: TenantId): String =
        "acp-scope:${ownerDigest(tenantId.value)}"

    public fun decodeAcpConfig(encoded: String): String? = runCatching {
        Base64.getUrlDecoder().decode(encoded).decodeToString()
    }.getOrNull()

    public fun deletedRoot(
        tenantId: TenantId,
        userId: UserId,
        rootId: AgentId,
        oldLifecycleCode: Char,
        hasSchedules: Boolean,
    ): String =
        "o:${ownerDigest(tenantId.value)}:${ownerDigest(userId.value)}:D:${rootId.value}:$oldLifecycleCode" +
            if (hasSchedules) ":s" else ""

    public fun deletedAgent(tenantId: TenantId, userId: UserId, agentId: AgentId): String =
        "o:${ownerDigest(tenantId.value)}:${ownerDigest(userId.value)}:T:${agentId.value}"

    public fun deletedSchedule(tenantId: TenantId, userId: UserId, rootId: AgentId): String =
        "o:${ownerDigest(tenantId.value)}:${ownerDigest(userId.value)}:S:${rootId.value}"

    public fun memberRemoved(tenantId: TenantId, userId: UserId): String =
        "o:${ownerDigest(tenantId.value)}:${ownerDigest(userId.value)}:M"
}
