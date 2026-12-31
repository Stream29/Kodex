package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.auth.AuthReason
import io.github.stream29.kodex.auth.AuthRejected
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentNameMatch
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.matchEnvironmentName
import io.github.stream29.kodex.eventbus.postgres.pgClockTimestamp
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.rpc.models.SaveUserNotificationHookReceipt
import io.github.stream29.kodex.rpc.models.SaveUserNotificationHookRequest
import io.github.stream29.kodex.rpc.models.UserNotificationHook
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind
import io.github.stream29.kodex.rpc.models.contentSha256
import java.util.UUID
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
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

public sealed interface SaveUserNotificationHookOutcome {
    public data class Saved(public val receipt: SaveUserNotificationHookReceipt) : SaveUserNotificationHookOutcome

    public data class EnvironmentRejected(public val match: EnvironmentNameMatch) : SaveUserNotificationHookOutcome {
        init {
            require(match !is EnvironmentNameMatch.Unique) {
                "EnvironmentRejected requires a non-unique EnvironmentNameMatch."
            }
        }
    }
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
    ): UserNotificationHook = when (val outcome = saveOutcome(caller, request)) {
        is SaveUserNotificationHookOutcome.Saved -> outcome.receipt.hook
        is SaveUserNotificationHookOutcome.EnvironmentRejected ->
            throw IllegalArgumentException("Environment '${request.environmentName}' is not available.")
    }

    /**
     * Authoritative `G137` persistence path keeping the existing `user_notification_hooks` schema.
     * Enforces hook management write ownership before resolving an optional by-name environment
     * selector against committed visible rows, then verifies the selected binding `FOR SHARE`.
     */
    public suspend fun saveOutcome(
        caller: UserContext,
        request: SaveUserNotificationHookRequest,
    ): SaveUserNotificationHookOutcome = database.suspendTransaction {
        require(request.name.isNotBlank() && request.command.isNotBlank())
        val owner = requireHookManagementOwner(caller)
        val requestedName = request.environmentName
        val resolvedEnvironmentId: String
        val selectedEnvironmentName: String?
        if (requestedName != null) {
            require(request.hookId == null && requestedName.isNotBlank())
            when (val match = matchVisibleEnvironment(caller, requestedName)) {
                is EnvironmentNameMatch.Unique -> {
                    resolvedEnvironmentId = match.environment.environmentId.value
                    selectedEnvironmentName = match.environment.displayName
                }
                else -> return@suspendTransaction SaveUserNotificationHookOutcome.EnvironmentRejected(match)
            }
        } else {
            val explicitId = requireNotNull(request.environmentId)
            require(explicitId.isNotBlank())
            resolvedEnvironmentId = explicitId
            selectedEnvironmentName = null
        }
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
        requireEnvironmentBinding(owner, resolvedEnvironmentId)
        val now = pgClockTimestamp()
        val id = targetId ?: UUID.randomUUID().toString()
        fun write(row: UpdateBuilder<*>) {
            row[hooks.name] = request.name
            row[hooks.command] = request.command
            row[hooks.environmentId] = resolvedEnvironmentId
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
        val saved = UserNotificationHook(
            id,
            request.kind,
            request.name,
            resolvedEnvironmentId,
            request.command,
            request.enabled,
        )
        SaveUserNotificationHookOutcome.Saved(
            SaveUserNotificationHookReceipt(
                hook = saved,
                selectedEnvironmentName = selectedEnvironmentName,
            ),
        )
    }

    private fun JdbcTransaction.matchVisibleEnvironment(
        caller: UserContext,
        name: String,
    ): EnvironmentNameMatch {
        val env = OwnedEnvironments
        val visible = env.select(
            env.environmentId,
            env.ownerKind,
            env.tenantId,
            env.userId,
            env.displayName,
            env.customDisplayName,
            env.osPlatform,
            env.hostname,
            env.revokedAt,
        ).where {
            (env.tenantId eq caller.tenantId.value) and ((env.userId eq caller.userId.value) or env.userId.isNull())
        }.orderBy(env.createdAt to SortOrder.ASC, env.environmentId to SortOrder.ASC).mapNotNull { row ->
            val envOwner = row.environmentOwner()
            if (envOwner == ResourceOwner.Platform || !envOwner.isVisibleTo(caller)) return@mapNotNull null
            val platformName = row[env.osPlatform].trim()
            val osPlatform = OsPlatform.entries.firstOrNull { it.name.equals(platformName, ignoreCase = true) }
                ?: error("Unknown os_platform in cloud_environments: '$platformName'")
            val displayName = row[env.customDisplayName]?.trim()?.takeIf { it.isNotEmpty() } ?: row[env.displayName]
            EnvironmentDescriptor(
                environmentId = EnvironmentId(row[env.environmentId]),
                owner = envOwner,
                displayName = displayName,
                osPlatform = osPlatform,
                hostname = row[env.hostname],
                status = if (row[env.revokedAt] == null) EnvironmentStatus.Offline else EnvironmentStatus.Revoked,
                connectionGeneration = null,
                lastHeartbeatEpochMillis = null,
            )
        }
        return visible.matchEnvironmentName(name)
    }

    public suspend fun delete(caller: UserContext, hookId: String): Boolean = database.suspendTransaction {
        requireHookManagementOwner(caller)
        val hooks = UserNotificationHooksTable
        hooks.deleteWhere { (hooks.userId eq caller.userId.value) and (hooks.hookId eq hookId) } == 1
    }

    /**
     * Authoritative `G138` by-name deletion: checks write authority, locks and uniquely resolves
     * `(kind, name)`, and deletes by original `hookId` within one transaction.
     */
    public suspend fun deleteByName(
        caller: UserContext,
        kind: UserNotificationHookKind,
        name: String,
    ): Boolean = database.suspendTransaction {
        requireHookManagementOwner(caller)
        val hooks = UserNotificationHooksTable
        val matchedId = hooks.select(hooks.hookId).where {
            (hooks.userId eq caller.userId.value) and (hooks.kind eq kind.dbValue) and (hooks.name eq name)
        }.forUpdate().singleOrNull()?.get(hooks.hookId) ?: return@suspendTransaction false
        hooks.deleteWhere { (hooks.userId eq caller.userId.value) and (hooks.hookId eq matchedId) } == 1
    }
}
