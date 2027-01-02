@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresErrorKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
import io.github.stream29.kodex.environment.host.EnvironmentHandshakePreflight
import io.github.stream29.kodex.environment.host.EnvironmentHandshakeRegisterResult
import io.github.stream29.kodex.environment.host.EnvironmentHandshakeRegistration
import io.github.stream29.kodex.environment.host.EnvironmentScopeTransferResult
import io.github.stream29.kodex.environment.host.EnvironmentStore
import io.github.stream29.kodex.environment.host.PersistedEnvironmentRecord
import io.github.stream29.kodex.eventbus.postgres.instantWithTimeZone
import io.github.stream29.kodex.eventbus.postgres.normalizeToPostgresMicros
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.canWriteBy
import io.github.stream29.kodex.identity.isDownwardClosedReference
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.identity.resolveResourceScopeTransfer
import io.github.stream29.kodex.shell.withDetectedShells
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import java.sql.Connection
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.updateReturning

internal object OwnedEnvironments : Table("cloud_environments") {
    val environmentId = text("environment_id")
    val ownerKind = text("owner_kind")
    val tenantId = text("tenant_id")
    val userId = text("user_id").nullable()
    val displayName = text("display_name")
    val customDisplayName = text("custom_display_name").nullable()
    val osPlatform = text("os_platform")
    val hostname = text("hostname")
    val nextConnectionGeneration = long("next_connection_generation")
    val autoDetectedShellsJson = text("auto_detected_shells_json")
    val hostDefaultShell = text("host_default_shell").nullable()
    val revokedAt = instantWithTimeZone("revoked_at").nullable()
    val lastHeartbeatAt = instantWithTimeZone("last_heartbeat_at").nullable()
    val createdAt = instantWithTimeZone("created_at")
}

internal fun ResultRow.environmentOwner(): ResourceOwner = with(OwnedEnvironments) {
    resourceOwner(get(ownerKind), get(tenantId), get(userId))
}

/** Lock the user before the environment, then check that the locked row still has the same owner. */
internal fun JdbcTransaction.writableEnvironment(
    caller: UserContext,
    id: EnvironmentId,
    expected: ResourceOwner?,
): ResultRow? {
    val env = OwnedEnvironments
    val active = (env.environmentId eq id.value) and env.revokedAt.isNull() and (env.tenantId eq caller.tenantId.value)
    val owner = expected ?: env.select(env.ownerKind, env.tenantId, env.userId).where { active }
        .singleOrNull()?.environmentOwner()?.takeIf { it.canWriteBy(caller) } ?: return null
    requireResourceWrite(caller, owner)
    return env.selectAll().where { active }.forUpdate().singleOrNull()?.takeIf { it.environmentOwner() == owner }
}

public class PostgresEnvironmentStore(
    private val database: PostgresDatabase,
    private val clock: Clock = Clock.System,
    private val onRevoked: (UserId) -> Unit = {},
) : EnvironmentStore {
    override val ioDispatcher: CoroutineDispatcher get() = database.ioDispatcher
    private val env = OwnedEnvironments
    private val fields = with(env) {
        listOf(environmentId, ownerKind, tenantId, userId, displayName, customDisplayName, osPlatform, hostname, revokedAt, lastHeartbeatAt, createdAt)
    }

    private class HandshakeAbortBeforeCommit : RuntimeException()

    private fun Long.toOptionalConnectionGeneration(): ConnectionGeneration? =
        if (this >= 1L) ConnectionGeneration(this) else null

    private fun JdbcTransaction.applyHandshakeStatementTimeouts(
        lockTimeoutMs: Long = HandshakePgLockTimeoutMillis,
        statementTimeoutMs: Long = HandshakePgStatementTimeoutMillis,
    ) {
        val jdbc = connection.connection as Connection
        jdbc.createStatement().use { stmt ->
            stmt.execute("SET LOCAL lock_timeout = '${lockTimeoutMs}ms'")
            stmt.execute("SET LOCAL statement_timeout = '${statementTimeoutMs}ms'")
        }
    }

    override fun inspectHandshakeEnvironment(environmentId: EnvironmentId): EnvironmentHandshakePreflight? =
        database.transaction {
            env.select(
                env.ownerKind, env.tenantId, env.userId, env.nextConnectionGeneration, env.lastHeartbeatAt,
            ).where { (env.environmentId eq environmentId.value) and env.revokedAt.isNull() }
                .singleOrNull()?.let { row ->
                    EnvironmentHandshakePreflight(
                        owner = row.environmentOwner(),
                        currentGeneration = row[env.nextConnectionGeneration].toOptionalConnectionGeneration(),
                        lastHeartbeatAt = row[env.lastHeartbeatAt]?.normalizeToPostgresMicros(),
                    )
                }
        }

    override fun inspectHandshakeEnvironmentLocked(environmentId: EnvironmentId): EnvironmentHandshakePreflight? =
        database.transaction {
            applyHandshakeStatementTimeouts()
            env.select(
                env.revokedAt, env.ownerKind, env.tenantId, env.userId, env.nextConnectionGeneration, env.lastHeartbeatAt,
            ).where { env.environmentId eq environmentId.value }
                .forUpdate()
                .singleOrNull()
                ?.takeIf { it[env.revokedAt] == null }
                ?.let { row ->
                    EnvironmentHandshakePreflight(
                        owner = row.environmentOwner(),
                        currentGeneration = row[env.nextConnectionGeneration].toOptionalConnectionGeneration(),
                        lastHeartbeatAt = row[env.lastHeartbeatAt]?.normalizeToPostgresMicros(),
                    )
                }
        }

    override fun registerHandshake(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
        discoveredShells: List<AutoDetectedShell>,
        hostDefaultShell: String?,
    ): EnvironmentHandshakeRegistration? = when (
        val res = registerHandshakeAttempt(
            environmentId = environmentId,
            displayName = displayName,
            osPlatform = osPlatform,
            hostname = hostname,
            discoveredShells = discoveredShells,
            hostDefaultShell = hostDefaultShell,
        )
    ) {
        is EnvironmentHandshakeRegisterResult.Committed -> res.registration
        else -> null
    }

    override fun registerHandshakeAttempt(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
        discoveredShells: List<AutoDetectedShell>,
        hostDefaultShell: String?,
        expectedOwner: ResourceOwner?,
        expectedPreviousGeneration: ConnectionGeneration?,
        checkExpectedPreviousGeneration: Boolean,
        beforeCommit: ((EnvironmentHandshakeRegistration) -> Boolean)?,
    ): EnvironmentHandshakeRegisterResult {
        val name = displayName.trim()
        val host = hostname.trim()
        require(name.isNotEmpty()) { "Environment displayName must not be blank." }
        require(host.isNotEmpty()) { "Environment hostname must not be blank." }
        return try {
            namedEnvironmentTransaction {
                applyHandshakeStatementTimeouts()
                val row = env.select(
                    env.revokedAt, env.ownerKind, env.tenantId, env.userId,
                    env.autoDetectedShellsJson, env.hostDefaultShell, env.nextConnectionGeneration,
                ).where { (env.environmentId eq environmentId.value) and env.revokedAt.isNull() }
                    .forUpdate().singleOrNull()
                    ?: return@namedEnvironmentTransaction EnvironmentHandshakeRegisterResult.Revoked
                val rowOwner = row.environmentOwner()
                if (expectedOwner != null && rowOwner != expectedOwner) {
                    return@namedEnvironmentTransaction EnvironmentHandshakeRegisterResult.OwnerChanged(rowOwner)
                }
                val previousGeneration = row[env.nextConnectionGeneration].toOptionalConnectionGeneration()
                if (checkExpectedPreviousGeneration && previousGeneration != expectedPreviousGeneration) {
                    return@namedEnvironmentTransaction EnvironmentHandshakeRegisterResult.AbortedBeforeCommit
                }
                val shells = if (discoveredShells.isNotEmpty() || hostDefaultShell != null) {
                    row.shellState(environmentId, osPlatform).withDetectedShells(discoveredShells, hostDefaultShell)
                } else null
                val registration = env.updateReturning(
                    listOf(env.nextConnectionGeneration, env.ownerKind, env.tenantId, env.userId),
                    where = { (env.environmentId eq environmentId.value) and env.revokedAt.isNull() },
                ) {
                    it[env.displayName] = name
                    it[env.osPlatform] = osPlatform.name
                    it[env.hostname] = host
                    it[env.lastHeartbeatAt] = clock.now()
                    if (shells != null) {
                        it[env.autoDetectedShellsJson] = encodeAutoDetectedShells(shells.autoDetected)
                        it[env.hostDefaultShell] = shells.hostDefaultShell
                    }
                    it[env.nextConnectionGeneration] = env.nextConnectionGeneration + 1L
                }.singleOrNull()?.let {
                    EnvironmentHandshakeRegistration(
                        generation = ConnectionGeneration(it[env.nextConnectionGeneration]),
                        owner = it.environmentOwner(),
                        previousGeneration = previousGeneration,
                    )
                } ?: return@namedEnvironmentTransaction EnvironmentHandshakeRegisterResult.Revoked
                if (beforeCommit != null && !beforeCommit(registration)) {
                    throw HandshakeAbortBeforeCommit()
                }
                EnvironmentHandshakeRegisterResult.Committed(registration)
            }
        } catch (_: HandshakeAbortBeforeCommit) {
            EnvironmentHandshakeRegisterResult.AbortedBeforeCommit
        }
    }

    override fun rollbackUnpublishedGeneration(
        environmentId: EnvironmentId,
        expectedNewGeneration: ConnectionGeneration,
        previousGeneration: ConnectionGeneration?,
    ): Boolean = database.transaction {
        applyHandshakeStatementTimeouts()
        val restoreValue = previousGeneration?.value ?: 0L
        env.update({
            (env.environmentId eq environmentId.value) and
                env.revokedAt.isNull() and
                (env.nextConnectionGeneration eq expectedNewGeneration.value)
        }) {
            it[env.nextConnectionGeneration] = restoreValue
        } == 1
    }

    private companion object {
        private const val HandshakePgLockTimeoutMillis: Long = 2_000L
        private const val HandshakePgStatementTimeoutMillis: Long = 3_000L
    }

    private fun <T> namedEnvironmentTransaction(block: JdbcTransaction.() -> T): T = try {
        database.transaction(block)
    } catch (failure: PostgresFailure) {
        if (failure.kind != PostgresErrorKind.UniqueViolation) throw failure
        throw IllegalArgumentException("Environment name is already in use.")
    }

    override fun renameEnvironment(
        caller: UserContext,
        expectedOwner: ResourceOwner,
        environmentId: EnvironmentId,
        displayName: String,
    ): Boolean {
        val name = requireNotNull(normalizeOptionalEnvironmentDisplayName(displayName))
        return namedEnvironmentTransaction {
            writableEnvironment(caller, environmentId, expectedOwner) ?: return@namedEnvironmentTransaction false
            env.update({
                (env.environmentId eq environmentId.value) and env.revokedAt.isNull()
            }) {
                it[customDisplayName] = name
            } > 0
        }
    }

    override fun transferEnvironmentScope(
        caller: UserContext,
        environmentId: EnvironmentId,
        targetScope: ResourceScope,
    ): EnvironmentScopeTransferResult = try {
        database.transaction {
            if (!hasScopeTransferAuthority(caller)) return@transaction EnvironmentScopeTransferResult.Forbidden
            val row = env.select(env.ownerKind, env.tenantId, env.userId)
                .where { (env.environmentId eq environmentId.value) and env.revokedAt.isNull() }
                .forUpdate().singleOrNull()
                ?: return@transaction EnvironmentScopeTransferResult.NotFound
            val currentOwner = row.environmentOwner()
            val nextOwner = resolveResourceScopeTransfer(caller, currentOwner, targetScope)
                ?: return@transaction EnvironmentScopeTransferResult.Forbidden
            if (nextOwner == currentOwner) {
                return@transaction EnvironmentScopeTransferResult.Transferred(currentOwner, changed = false)
            }
            val updated = env.update({
                (env.environmentId eq environmentId.value) and env.revokedAt.isNull() and
                    (env.ownerKind eq currentOwner.dbKind) and (env.tenantId eq currentOwner.dbTenantId!!) and
                    (env.userId eq currentOwner.dbUserId)
            }) {
                it[ownerKind] = nextOwner.dbKind
                it[userId] = nextOwner.dbUserId
                it[nextConnectionGeneration] = env.nextConnectionGeneration + 1L
            }
            check(updated == 1)
            EnvironmentScopeTransferResult.Transferred(nextOwner, changed = true)
        }
    } catch (failure: PostgresFailure) {
        if (failure.kind == PostgresErrorKind.UniqueViolation) EnvironmentScopeTransferResult.NameConflict else throw failure
    }

    private fun current(environmentId: EnvironmentId, generation: ConnectionGeneration) =
        (env.environmentId eq environmentId.value) and env.revokedAt.isNull() and
            (env.nextConnectionGeneration eq generation.value)

    override fun isCurrentGeneration(environmentId: EnvironmentId, generation: ConnectionGeneration): Boolean = database.transaction {
        env.select(env.environmentId).where { current(environmentId, generation) }.singleOrNull() != null
    }

    override fun updateEnvironmentHeartbeat(
        environmentId: EnvironmentId,
        heartbeatAt: Instant,
        generation: ConnectionGeneration,
    ): Boolean = database.transaction {
        env.update({ current(environmentId, generation) }) { it[lastHeartbeatAt] = heartbeatAt } > 0
    }

    override fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean = database.transaction {
        env.select(env.environmentId).where { (env.environmentId eq environmentId.value) and env.revokedAt.isNull() }.none()
    }

    override fun listEnvironments(): List<PersistedEnvironmentRecord> = database.transaction {
        env.select(fields).orderBy(env.createdAt to SortOrder.ASC, env.environmentId to SortOrder.ASC).map(::record)
    }

    /** Lists revoked and active environments visible to [caller] without taking a user row lock. */
    override fun listVisibleEnvironments(caller: UserContext): List<PersistedEnvironmentRecord> = database.transaction {
        env.select(fields).where {
            (env.tenantId eq caller.tenantId.value) and ((env.userId eq caller.userId.value) or env.userId.isNull())
        }.orderBy(env.createdAt to SortOrder.ASC, env.environmentId to SortOrder.ASC).map(::record)
    }

    override fun bindEnvironment(caller: UserContext, environmentId: EnvironmentId): PersistedEnvironmentRecord? = database.transaction {
        env.select(fields).where {
            (env.environmentId eq environmentId.value) and (env.tenantId eq caller.tenantId.value) and env.revokedAt.isNull()
        }.singleOrNull()?.takeIf { it.environmentOwner().isVisibleTo(caller) }?.let(::record)
    }

    public suspend fun isMcpStdioEnvironmentAvailable(owner: ResourceOwner, value: String): Boolean {
        val id = runCatching { EnvironmentId(value) }.getOrElse { return false }
        return database.suspendTransaction {
            env.select(env.ownerKind, env.tenantId, env.userId).where { (env.environmentId eq id.value) and env.revokedAt.isNull() }
                .singleOrNull()?.environmentOwner()?.let { owner.isDownwardClosedReference(it) } == true
        }
    }

    public fun revokeEnvironmentAndTokens(
        caller: UserContext,
        expectedOwner: ResourceOwner?,
        environmentId: EnvironmentId,
        tokens: PostgresAuthTokenStore,
    ): Pair<Boolean, List<String>> =
        database.transaction {
            writableEnvironment(caller, environmentId, expectedOwner) ?: return@transaction false to emptyList<String>()
            val now = clock.now()
            val updated = env.update({ (env.environmentId eq environmentId.value) and env.revokedAt.isNull() }) {
                it[revokedAt] = now
            } > 0
            val revoked = tokens.revokeBoundTokens(this, environmentId, now)
            (updated || revoked.isNotEmpty()) to revoked
        }.also { if (it.first) onRevoked(caller.userId) }

    private fun record(row: ResultRow): PersistedEnvironmentRecord {
        val platform = row[env.osPlatform].trim()
        return PersistedEnvironmentRecord(
            environmentId = EnvironmentId(row[env.environmentId]),
            owner = row.environmentOwner(),
            displayName = row[env.customDisplayName]?.trim()?.takeIf { it.isNotEmpty() } ?: row[env.displayName],
            osPlatform = OsPlatform.entries.firstOrNull { it.name.equals(platform, ignoreCase = true) }
                ?: error("Unknown os_platform in cloud_environments: '$platform'"),
            hostname = row[env.hostname],
            revokedAt = row[env.revokedAt],
            lastHeartbeatAt = row[env.lastHeartbeatAt],
            createdAt = row[env.createdAt],
        )
    }
}
