package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.eventbus.postgres.pgClockTimestamp
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.models.UserNotificationHook
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind
import java.util.UUID
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update

private val UserNotificationHookKind.dbValue: String get() = when (this) {
    UserNotificationHookKind.Notification -> "notification"
    UserNotificationHookKind.TuiLocalError -> "tui_local_error"
}

public class PostgresUserNotificationHookStore(private val database: PostgresDatabase) {
    public suspend fun list(caller: UserContext, kind: UserNotificationHookKind): List<UserNotificationHook> =
        read(caller, kind, dispatch = false)

    /** Disabled and dangling hooks are editable but cannot execute. */
    public suspend fun forDispatch(caller: UserContext, kind: UserNotificationHookKind): List<UserNotificationHook> =
        read(caller, kind, dispatch = true)

    private suspend fun read(
        caller: UserContext, kind: UserNotificationHookKind, dispatch: Boolean,
    ): List<UserNotificationHook> = database.suspendTransaction {
        requireResourceWrite(caller, ResourceOwner.User(caller.userId, caller.tenantId))
        val hooks = UserNotificationHooksTable
        val env = OwnedEnvironments
        val own = (hooks.userId eq caller.userId.value) and (hooks.kind eq kind.dbValue)
        val query = if (dispatch) {
            hooks.join(env, JoinType.INNER, hooks.environmentId, env.environmentId).select(hooks.columns).where {
                own and (hooks.enabled eq true) and env.revokedAt.isNull() and (env.tenantId eq caller.tenantId.value) and
                    (env.userId.isNull() or (env.userId eq caller.userId.value))
            }
        } else hooks.selectAll().where { own }
        query.orderBy(hooks.createdAt).orderBy(hooks.hookId).map { row ->
            UserNotificationHook(
                row[hooks.hookId], kind, row[hooks.name], row[hooks.environmentId], row[hooks.command], row[hooks.enabled],
            )
        }
    }

    /** Insert with a server-generated id, or update only an existing hook of the same user and kind. */
    public suspend fun save(
        caller: UserContext,
        kind: UserNotificationHookKind,
        name: String,
        environmentId: String,
        command: String,
        enabled: Boolean,
        hookId: String? = null,
    ): UserNotificationHook = database.suspendTransaction {
        require(name.isNotBlank() && command.isNotBlank() && environmentId.isNotBlank())
        val owner = ResourceOwner.User(caller.userId, caller.tenantId)
        requireResourceWrite(caller, owner)
        requireEnvironmentBinding(owner, environmentId)
        val hooks = UserNotificationHooksTable
        val now = pgClockTimestamp()
        val id = hookId ?: UUID.randomUUID().toString()
        fun write(row: UpdateBuilder<*>) {
            row[hooks.name] = name
            row[hooks.command] = command
            row[hooks.environmentId] = environmentId
            row[hooks.enabled] = enabled
            row[hooks.updatedAt] = now
        }
        if (hookId == null) {
            hooks.insert {
                it[hooks.hookId] = id
                it[hooks.userId] = caller.userId.value
                it[hooks.kind] = kind.dbValue
                it[hooks.createdAt] = now
                write(it)
            }
        } else {
            val changed = hooks.update({
                (hooks.hookId eq id) and (hooks.userId eq caller.userId.value) and (hooks.kind eq kind.dbValue)
            }) { write(it) }
            require(changed == 1) { "Hook is unavailable." }
        }
        UserNotificationHook(id, kind, name, environmentId, command, enabled)
    }

    public suspend fun delete(caller: UserContext, hookId: String): Boolean = database.suspendTransaction {
        requireResourceWrite(caller, ResourceOwner.User(caller.userId, caller.tenantId))
        val hooks = UserNotificationHooksTable
        hooks.deleteWhere { (hooks.userId eq caller.userId.value) and (hooks.hookId eq hookId) } == 1
    }
}
