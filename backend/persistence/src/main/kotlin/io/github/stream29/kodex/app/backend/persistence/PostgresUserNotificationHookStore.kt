package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.auth.AuthReason
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.eventbus.postgres.pgClockTimestamp
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.models.SaveUserNotificationHookRequest
import io.github.stream29.kodex.rpc.models.UserNotificationHook
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind
import io.github.stream29.kodex.rpc.models.contentSha256
import java.util.UUID
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.anyFrom
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update

private val UserNotificationHookKind.dbValue: String get() = when (this) {
    UserNotificationHookKind.Notification -> "notification"
    UserNotificationHookKind.TuiLocalError -> "tui_local_error"
}

private fun JdbcTransaction.requireHookManagementOwner(caller: UserContext): ResourceOwner.User {
    val owner = ResourceOwner.User(caller.userId, caller.tenantId)
    requireResourceWrite(caller, owner) { throw AuthRejected(AuthReason.FORBIDDEN) }
    return owner
}

public class PostgresUserNotificationHookStore(private val database: PostgresDatabase) {
    public suspend fun list(caller: UserContext, kind: UserNotificationHookKind): List<UserNotificationHook> =
        read(caller, kind, dispatch = false)

    /** Disabled and dangling hooks are editable but cannot execute. */
    public suspend fun forDispatch(caller: UserContext, kind: UserNotificationHookKind): List<UserNotificationHook> =
        read(caller, kind, dispatch = true)

    public suspend fun recheckFrontendErrorHooks(
        caller: UserContext, hookIds: List<String>,
    ): Set<UserNotificationHook> = database.suspendTransaction {
        val kind = UserNotificationHookKind.TuiLocalError
        hookQuery(caller, kind, dispatch = true)
            .andWhere { UserNotificationHooksTable.hookId eq anyFrom(hookIds) }
            .mapTo(HashSet()) { it.toHook(kind) }
    }

    private suspend fun read(
        caller: UserContext, kind: UserNotificationHookKind, dispatch: Boolean,
    ): List<UserNotificationHook> = database.suspendTransaction {
        val hooks = UserNotificationHooksTable
        hookQuery(caller, kind, dispatch).orderBy(hooks.createdAt).orderBy(hooks.hookId).map { it.toHook(kind) }
    }

    private fun JdbcTransaction.hookQuery(
        caller: UserContext, kind: UserNotificationHookKind, dispatch: Boolean,
    ): Query {
        if (dispatch) {
            requireResourceWrite(caller, ResourceOwner.User(caller.userId, caller.tenantId))
        } else {
            requireHookManagementOwner(caller)
        }
        val hooks = UserNotificationHooksTable
        val env = OwnedEnvironments
        val own = (hooks.userId eq caller.userId.value) and (hooks.kind eq kind.dbValue)
        return if (dispatch) {
            hooks.join(env, JoinType.INNER, hooks.environmentId, env.environmentId).select(hooks.columns).where {
                own and (hooks.enabled eq true) and env.revokedAt.isNull() and (env.tenantId eq caller.tenantId.value) and
                    (env.userId.isNull() or (env.userId eq caller.userId.value))
            }
        } else hooks.selectAll().where { own }
    }

    private fun ResultRow.toHook(kind: UserNotificationHookKind): UserNotificationHook = UserNotificationHook(
        this[UserNotificationHooksTable.hookId],
        kind,
        this[UserNotificationHooksTable.name],
        this[UserNotificationHooksTable.environmentId],
        this[UserNotificationHooksTable.command],
        this[UserNotificationHooksTable.enabled],
    )

    /** Insert with a server-generated id, or update only a matching row of the same user and kind. */
    public suspend fun save(
        caller: UserContext,
        request: SaveUserNotificationHookRequest,
    ): UserNotificationHook = database.suspendTransaction {
        require(request.name.isNotBlank() && request.command.isNotBlank() && request.environmentId.isNotBlank())
        val owner = requireHookManagementOwner(caller)
        val hooks = UserNotificationHooksTable
        val targetId = request.hookId
        val existing = if (targetId != null) {
            hooks.selectAll().where {
                (hooks.hookId eq targetId) and (hooks.userId eq caller.userId.value) and (hooks.kind eq request.kind.dbValue)
            }.forUpdate().singleOrNull()?.toHook(request.kind)
        } else null
        if (existing != null && existing.contentSha256() != request.expectedSha256) {
            rejectBusiness(BusinessErrorCode.USER_NOTIFICATION_HOOK_CONFLICT)
        }
        requireEnvironmentBinding(owner, request.environmentId)
        val now = pgClockTimestamp()
        val id = targetId ?: UUID.randomUUID().toString()
        fun write(row: UpdateBuilder<*>) {
            row[hooks.name] = request.name
            row[hooks.command] = request.command
            row[hooks.environmentId] = request.environmentId
            row[hooks.enabled] = request.enabled
            row[hooks.updatedAt] = now
        }
        if (targetId == null) {
            hooks.insert {
                it[hooks.hookId] = id
                it[hooks.userId] = caller.userId.value
                it[hooks.kind] = request.kind.dbValue
                it[hooks.createdAt] = now
                write(it)
            }
        } else {
            if (existing == null) rejectBusiness(BusinessErrorCode.NOT_FOUND)
            val changed = hooks.update({
                (hooks.hookId eq id) and (hooks.userId eq caller.userId.value) and (hooks.kind eq request.kind.dbValue)
            }) { write(it) }
            check(changed == 1)
        }
        UserNotificationHook(id, request.kind, request.name, request.environmentId, request.command, request.enabled)
    }

    public suspend fun delete(caller: UserContext, hookId: String): Boolean = database.suspendTransaction {
        requireHookManagementOwner(caller)
        val hooks = UserNotificationHooksTable
        hooks.deleteWhere { (hooks.userId eq caller.userId.value) and (hooks.hookId eq hookId) } == 1
    }
}
