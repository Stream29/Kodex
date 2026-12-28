package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeExclusiveLock
import io.github.stream29.kodex.auth.AuthReason
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.auth.AuthTransaction
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.auth.RemovalFence
import io.github.stream29.kodex.auth.TenantMembership
import io.github.stream29.kodex.auth.TenantStore
import io.github.stream29.kodex.auth.UserPasswordRecord
import io.github.stream29.kodex.auth.UserSessionProfile
import io.github.stream29.kodex.auth.UserStore
import io.github.stream29.kodex.auth.requireMemberTransition
import io.github.stream29.kodex.auth.requireOwnershipTransfer
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.parseDynamicEventIdOrNull
import io.github.stream29.kodex.eventbus.postgres.cancelScheduleJobsInOrder
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.models.LoginIdentity
import io.github.stream29.kodex.rpc.models.TenantInfo
import io.github.stream29.kodex.rpc.models.TenantMemberInfo
import io.github.stream29.kodex.rpc.models.normalizeDisplayName
import io.github.stream29.kodex.scheduler.contract.JobKind
import java.sql.Connection
import java.sql.SQLException
import java.sql.Types
import kotlin.time.Clock
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.updateReturning
import org.postgresql.util.PSQLException

internal class PostgresAuthTransaction(val transaction: JdbcTransaction, override val user: UserContext) : AuthTransaction
internal val AuthTransaction.jdbc: JdbcTransaction get() = (this as PostgresAuthTransaction).transaction

internal fun JdbcTransaction.insertTenant(name: String): TenantId =
    (connection.connection as Connection).prepareStatement(
        """INSERT INTO tenants (name, created_at, updated_at)
           VALUES (?, statement_timestamp(), statement_timestamp())
           RETURNING tenant_id""",
    ).use { stmt ->
        stmt.setString(1, name)
        stmt.executeQuery().use { rows ->
            check(rows.next()) { "Inserting tenant did not return tenant_id." }
            TenantId(rows.getString(1))
        }
    }

internal fun JdbcTransaction.insertUser(
    tenantId: TenantId,
    username: LoginIdentity.Username,
    email: LoginIdentity.Email?,
    displayName: String,
    passwordHash: String,
    role: TenantRole,
): UserId {
    val normalizedDisplayName = normalizeDisplayName(displayName)
        ?: throw AuthRejected(AuthReason.INVALID_INPUT)
    require(passwordHash.isNotBlank()) { "Password hash must not be blank." }
    return try {
        (connection.connection as Connection).prepareStatement(
            """INSERT INTO users (tenant_id, username, email, display_name, password_hash, password_updated_at, tenant_role, created_at)
               VALUES (?, ?, ?, ?, ?, statement_timestamp(), ?, statement_timestamp())
               RETURNING user_id""",
        ).use { stmt ->
            stmt.setString(1, tenantId.value)
            stmt.setString(2, username.value)
            if (email != null) stmt.setString(3, email.value) else stmt.setNull(3, Types.VARCHAR)
            stmt.setString(4, normalizedDisplayName)
            stmt.setString(5, passwordHash)
            stmt.setString(6, role.name.lowercase())
            stmt.executeQuery().use { rows ->
                check(rows.next()) { "Inserting user did not return user_id." }
                UserId(rows.getString(1))
            }
        }
    } catch (failure: SQLException) {
        if (isLoginIdentityConflict(failure)) throw AuthRejected(AuthReason.LOGIN_IDENTITY_UNAVAILABLE)
        throw failure
    }
}

private fun isLoginIdentityConflict(failure: SQLException): Boolean {
    val psql = generateSequence<Throwable>(failure) { it.cause }
        .filterIsInstance<PSQLException>()
        .firstOrNull()
        ?: return false
    if (psql.sqlState != "23505") return false
    val server = psql.serverErrorMessage ?: return false
    if (server.table != "users") return false
    val constraint = server.constraint ?: return false
    return constraint == "users_username_key" || constraint == "users_email_key"
}

/** Local operations only. The two inserts either provision a new tenant together or both roll back. [email] must be null; bind and verify it after sign-in. */
public fun PostgresDatabase.provisionTenantOwner(
    name: String,
    username: LoginIdentity.Username,
    email: LoginIdentity.Email?,
    displayName: String,
    passwordHash: String,
): UserContext {
    require(email == null) { "Provisioning a tenant owner must not set an email; bind and verify it after sign-in." }
    return transaction {
        val trimmedName = name.trim()
        require(trimmedName.isNotEmpty() && '\u0000' !in name) { "Tenant name must not be blank or contain NUL." }
        val normalizedDisplayName = requireNotNull(normalizeDisplayName(displayName)) { "Invalid display name." }
        require(passwordHash.isNotBlank()) { "Password hash must not be blank." }
        val tenantId = insertTenant(trimmedName)
        val userId = insertUser(
            tenantId = tenantId,
            username = username,
            email = null,
            displayName = normalizedDisplayName,
            passwordHash = passwordHash,
            role = TenantRole.Owner,
        )
        UserContext(userId, tenantId, TenantRole.Owner)
    }
}

internal fun ResultRow.userContext(): UserContext = UserContext(
    UserId(this[AuthUsers.userId]), TenantId(this[AuthUsers.tenantId]), tenantRole(this[AuthUsers.role]),
)

internal fun activeUser(id: UserId, lock: Boolean = false): UserContext? = with(AuthUsers) {
    val query = select(userId, tenantId, role).where { (userId eq id.value) and isActive() }
    (if (lock) query.forUpdate() else query).singleOrNull()?.userContext()
}

internal fun JdbcTransaction.lockTenant(tenantId: TenantId, forUpdate: Boolean = false) {
    val mode = if (forUpdate) "FOR UPDATE" else "FOR SHARE"
    (connection.connection as Connection).prepareStatement(
        "SELECT 1 FROM tenants WHERE tenant_id = ? AND deleting_at IS NULL $mode",
    ).use { stmt ->
        stmt.setString(1, tenantId.value)
        stmt.executeQuery().use { rows ->
            if (!rows.next()) throw AuthRejected(AuthReason.FORBIDDEN)
        }
    }
}

internal fun lockCaller(caller: UserContext, managerOnly: Boolean = false, ownerOnly: Boolean = false): UserContext {
    val current = activeUser(caller.userId, lock = true)
    if (current != caller ||
        (managerOnly && !current.role.canManageTenant) ||
        (ownerOnly && current.role != TenantRole.Owner)
    ) throw AuthRejected(AuthReason.FORBIDDEN)
    return current
}

/** Settle TargetDeleted and enqueue wakeups in this transaction; capture Redis/OSS cleanup before cascade. */
public fun interface MemberDeletionEffects {
    public fun settle(
        tx: JdbcTransaction, fence: RemovalFence, agents: Set<AgentId>, pendingTargets: List<String>,
    ): suspend () -> Unit
}

public class PostgresUserTenantStore(
    private val database: PostgresDatabase,
    private val effects: MemberDeletionEffects,
    private val onRevoked: (UserId) -> Unit,
) : UserStore, TenantStore {
    private fun account(id: UserId, lock: Boolean): UserPasswordRecord? = with(AuthUsers) {
        val query = select(userId, tenantId, role, passwordHash).where { (userId eq id.value) and deletingAt.isNull() }
        (if (lock) query.forUpdate() else query).singleOrNull()?.let { UserPasswordRecord(it.userContext(), it[passwordHash]) }
    }

    private fun accountByLogin(login: LoginIdentity, lock: Boolean): UserPasswordRecord? = with(AuthUsers) {
        val match = when (login) {
            is LoginIdentity.Username -> username eq login.value
            is LoginIdentity.Email -> email eq login.value
        }
        val query = select(userId, tenantId, role, passwordHash).where { match and deletingAt.isNull() }
        (if (lock) query.forUpdate() else query).singleOrNull()?.let { UserPasswordRecord(it.userContext(), it[passwordHash]) }
    }

    override fun read(userId: UserId): UserPasswordRecord? = database.transaction { account(userId, false) }

    override fun readByLogin(login: LoginIdentity): UserPasswordRecord? = database.transaction { accountByLogin(login, false) }

    override fun <T> issueIfUnchanged(previous: UserPasswordRecord, issue: AuthTransaction.() -> T): T? =
        database.transaction {
            if (account(previous.user.userId, true) != previous) null else issue(PostgresAuthTransaction(this, previous.user))
        }

    override fun resetPassword(
        expected: UserPasswordRecord,
        passwordHash: String,
        browser: BusinessCredentialKey.Browser?,
    ): Boolean = database.transaction {
        val id = expected.user.userId
        val current = account(id, true)
        if (browser == null) {
            if (current != expected) return@transaction false
        } else {
            if (current == null || current.user != expected.user) throw AuthRejected(AuthReason.UNAUTHENTICATED)
            if (!AuthSessions.consumeActive(this, id, browser.sessionHash, delete = current == expected)) {
                throw AuthRejected(AuthReason.UNAUTHENTICATED)
            }
            if (current != expected) return@transaction false
        }
        AuthUsers.update({ AuthUsers.userId eq id.value }) {
            it[AuthUsers.passwordHash] = passwordHash
            it[passwordUpdatedAt] = Clock.System.now()
        }
        AuthSessions.deleteWhere { userId eq id.value }
        deleteEmailChallengesForUser(id)
        true
    }.also { if (it) onRevoked(expected.user.userId) }

    override fun revokeBrowserSessions(caller: UserContext) {
        database.transaction {
            lockCaller(caller)
            AuthSessions.deleteWhere { userId eq caller.userId.value }
        }
        onRevoked(caller.userId)
    }

    override suspend fun membership(caller: UserContext): TenantMembership = database.suspendTransaction {
        if (activeUser(caller.userId) != caller) throw AuthRejected(AuthReason.FORBIDDEN)
        val tenant = AuthTenants.selectAll().where { AuthTenants.tenantId eq caller.tenantId.value }.single()
        val members = with(AuthUsers) {
            select(userId, username, displayName, role, createdAt)
                .where { (tenantId eq caller.tenantId.value) and deletingAt.isNull() }
                .orderBy(username to SortOrder.ASC)
                .map {
                    TenantMemberInfo(
                        userId = UserId(it[userId]),
                        username = it[username],
                        displayName = it[displayName],
                        role = tenantRole(it[role]),
                        createdAt = it[createdAt],
                    )
                }
        }
        TenantMembership(
            TenantInfo(caller.tenantId, tenant[AuthTenants.name], tenant[AuthTenants.createdAt], tenant[AuthTenants.updatedAt]),
            members,
        )
    }

    override suspend fun sessionProfile(caller: UserContext): UserSessionProfile? = database.suspendTransaction {
        AuthUsers.innerJoin(AuthTenants, { AuthUsers.tenantId }, { AuthTenants.tenantId })
            .select(
                AuthUsers.userId,
                AuthUsers.tenantId,
                AuthUsers.role,
                AuthUsers.username,
                AuthUsers.email,
                AuthUsers.displayName,
                AuthTenants.name,
            )
            .where {
                (AuthUsers.userId eq caller.userId.value) and
                    (AuthUsers.tenantId eq caller.tenantId.value) and
                    (AuthUsers.role eq caller.role.name.lowercase()) and
                    AuthUsers.isActive() and
                    AuthTenants.deletingAt.isNull()
            }
            .singleOrNull()
            ?.let {
                UserSessionProfile(
                    user = it.userContext(),
                    username = it[AuthUsers.username],
                    email = it[AuthUsers.email],
                    displayName = it[AuthUsers.displayName],
                    tenantName = it[AuthTenants.name],
                )
            }
    }

    override suspend fun rename(caller: UserContext, name: String) {
        database.suspendTransaction {
            lockTenant(caller.tenantId, forUpdate = true)
            lockCaller(caller, managerOnly = true)
            AuthTenants.update({ AuthTenants.tenantId eq caller.tenantId.value }) {
                it[AuthTenants.name] = name
                it[updatedAt] = Clock.System.now()
            }
        }
    }

    override suspend fun updateProfile(caller: UserContext, displayName: String) {
        database.suspendTransaction {
            lockCaller(caller)
            AuthUsers.update({ AuthUsers.userId eq caller.userId.value }) { it[AuthUsers.displayName] = displayName }
        }
    }

    private fun lockMembers(caller: UserContext, ownerOnly: Boolean = false): List<ResultRow> = with(AuthUsers) {
        val rows = select(userId, tenantId, role, deletingAt).where { tenantId eq caller.tenantId.value }
            .orderBy(userId).forUpdate().toList()
        val allowed = if (ownerOnly) caller.role == TenantRole.Owner else caller.role.canManageTenant
        if (!allowed || rows.none { it[deletingAt] == null && it.userContext() == caller }) {
            throw AuthRejected(AuthReason.FORBIDDEN)
        }
        rows
    }

    private fun List<ResultRow>.active(): List<UserContext> = filter { it[AuthUsers.deletingAt] == null }.map { it.userContext() }

    override suspend fun changeRole(caller: UserContext, target: UserId, role: TenantRole) {
        database.suspendTransaction {
            lockTenant(caller.tenantId, forUpdate = false)
            requireMemberTransition(caller, lockMembers(caller).active(), target, role)
            AuthUsers.update({ AuthUsers.userId eq target.value }) { it[AuthUsers.role] = role.name.lowercase() }
        }
        onRevoked(target)
    }

    override suspend fun transferOwnership(caller: UserContext, target: UserId) {
        database.suspendTransaction {
            lockTenant(caller.tenantId, forUpdate = true)
            val active = lockMembers(caller, ownerOnly = true).active()
            requireOwnershipTransfer(caller, active, target)
            // Demote the outgoing owner before promoting the target so the partial unique index holds throughout.
            check(
                AuthUsers.update({
                    (AuthUsers.userId eq caller.userId.value) and (AuthUsers.tenantId eq caller.tenantId.value) and
                        (AuthUsers.role eq "owner") and AuthUsers.deletingAt.isNull()
                }) { it[role] = "admin" } == 1,
            )
            check(
                AuthUsers.update({
                    (AuthUsers.userId eq target.value) and (AuthUsers.tenantId eq caller.tenantId.value) and
                        AuthUsers.deletingAt.isNull()
                }) { it[role] = "owner" } == 1,
            )
        }
        onRevoked(caller.userId)
        onRevoked(target)
    }

    override suspend fun beginRemoval(caller: UserContext, target: UserId): RemovalFence = database.suspendTransaction {
        lockTenant(caller.tenantId, forUpdate = false)
        val members = lockMembers(caller)
        val existing = members.singleOrNull { it[AuthUsers.userId] == target.value }?.get(AuthUsers.deletingAt)
        val timestamp = existing ?: run {
            requireMemberTransition(caller, members.active(), target, null)
            AuthUsers.updateReturning(listOf(AuthUsers.deletingAt), where = { AuthUsers.userId eq target.value }) {
                it[deletingAt] = Clock.System.now()
            }.single()[AuthUsers.deletingAt]!!
        }
        deleteEmailChallengesForUser(target)
        RemovalFence(ResourceOwner.User(target, caller.tenantId), timestamp)
    }.also { onRevoked(target) }

    override suspend fun pendingRemovals(): List<RemovalFence> = database.suspendTransaction {
        with(AuthUsers) {
            select(userId, tenantId, deletingAt).where { deletingAt.isNotNull() }.map {
                RemovalFence(ResourceOwner.User(UserId(it[userId]), TenantId(it[tenantId])), it[deletingAt]!!)
            }
        }
    }

    override suspend fun finishRemoval(fence: RemovalFence): (suspend () -> Unit)? = database.suspendTransaction {
        exec("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
        val owner = fence.owner
        val match = with(AuthUsers) {
            (userId eq owner.userId.value) and (tenantId eq owner.tenantId.value) and (deletingAt eq fence.deletingAt)
        }
        if (AuthUsers.select(AuthUsers.userId).where { match }.forUpdate().singleOrNull() == null) return@suspendTransaction null
        val jdbc = connection.connection as Connection
        val roots = jdbc.ownedAgents(owner, rootsOnly = true)
        roots.forEach { acquireSessionTreeExclusiveLock(it) }
        val agents = jdbc.ownedAgents(owner, rootsOnly = false)
        val schedules = jdbc.prepareStatement("SELECT schedule_id FROM schedules WHERE root_agent_id = ANY(?)").use { stmt ->
            stmt.setObject(1, roots.map { it.value }.toIntArray())
            stmt.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getLong(1)) } }
        }
        val targets = jdbc.removeListeners(owner.tenantId, agents)
        val cleanup = effects.settle(this, fence, agents, targets)
        if (targets.isNotEmpty()) {
            jdbc.prepareStatement("SELECT 1 FROM pending_events WHERE event_id = ANY(?) AND payload IS NULL LIMIT 1").use { stmt ->
                stmt.setObject(1, targets.toTypedArray())
                stmt.executeQuery().use { check(!it.next()) { "Unsettled member deletion events" } }
            }
        }
        jdbc.cancelAwaitTimeouts(agents)
        cancelScheduleJobsInOrder(schedules)
        check(AuthUsers.deleteWhere { match } == 1)
        insertAdminAuditLogTx(
            tx = this,
            sourceIp = "worker",
            action = "user.delete.finish",
            targetType = "user",
            targetId = owner.userId.value,
            outcome = "succeeded",
            rawDetail = mapOf("tenantId" to owner.tenantId.value),
        )
        cleanup
    }
}

private fun Connection.cancelAwaitTimeouts(agents: Set<AgentId>) {
    if (agents.isEmpty()) return
    // AwaitTimeoutJob keys start with the exact agent id followed by a colon. Lock before schedule.fire.
    prepareStatement(
        """WITH owned AS (
               SELECT kind, job_key FROM scheduled_jobs WHERE kind = ? AND split_part(job_key, ':', 1) = ANY(?)
               ORDER BY job_key FOR UPDATE
           ) DELETE FROM scheduled_jobs j USING owned WHERE j.kind = owned.kind AND j.job_key = owned.job_key""",
    ).use { stmt ->
        stmt.setString(1, JobKind.AwaitTimeout.value)
        stmt.setObject(2, agents.map { it.value.toString() }.toTypedArray())
        stmt.executeUpdate()
    }
}

private fun Connection.ownedAgents(owner: ResourceOwner.User, rootsOnly: Boolean): Set<AgentId> {
    val suffix = if (rootsOnly) "AND parent_agent_id IS NULL ORDER BY agent_id" else "ORDER BY agent_id FOR UPDATE"
    return prepareStatement("SELECT agent_id FROM agents WHERE owner_user_id = ? AND tenant_id = ? $suffix").use { stmt ->
        stmt.setString(1, owner.userId.value)
        stmt.setString(2, owner.tenantId.value)
        stmt.executeQuery().use { rows -> buildSet { while (rows.next()) add(AgentId(rows.getInt(1))) } }
    }
}

private fun Connection.removeListeners(tenant: TenantId, agents: Set<AgentId>): List<String> {
    if (agents.isEmpty()) return emptyList()
    val ids = agents.map { it.value }.toIntArray()
    val candidates = prepareStatement(
        """SELECT event_id FROM pending_events WHERE tenant_id = ? AND payload IS NULL AND
           (listeners && ? OR split_part(event_id, ':', 2) = ANY(?)) ORDER BY event_id FOR UPDATE""",
    ).use { stmt ->
        stmt.setString(1, tenant.value)
        stmt.setObject(2, ids)
        stmt.setObject(3, ids.map { it.toString() }.toTypedArray())
        stmt.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
    }
    if (candidates.isEmpty()) return emptyList()
    prepareStatement(
        """UPDATE pending_events SET listeners = ARRAY(SELECT x FROM unnest(listeners) x WHERE x <> ALL(?)),
           updated_at = now() WHERE event_id = ANY(?) AND listeners && ?""",
    ).use { stmt ->
        stmt.setObject(1, ids)
        stmt.setObject(2, candidates.toTypedArray())
        stmt.setObject(3, ids)
        stmt.executeUpdate()
    }
    return prepareStatement("SELECT event_id FROM pending_events WHERE event_id = ANY(?) AND cardinality(listeners) > 0 ORDER BY event_id").use { stmt ->
        stmt.setObject(1, candidates.toTypedArray())
        stmt.executeQuery().use { rows ->
            buildList {
                while (rows.next()) {
                    val id = rows.getString(1)
                    val target = when (val event = parseDynamicEventIdOrNull(id)) {
                        is DynamicEventId.Completed -> event.agent
                        is DynamicEventId.Resolved -> event.agent
                        is DynamicEventId.Stopped -> event.agent
                        is DynamicEventId.Exited -> event.ref.parseAgentAddressOrNull()?.agentId?.let(::AgentId)
                        null -> null
                    }
                    if (target in agents) add(id)
                }
            }
        }
    }
}
