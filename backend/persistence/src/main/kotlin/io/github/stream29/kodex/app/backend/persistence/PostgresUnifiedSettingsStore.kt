package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.backend.persistence.schema.requireCloudSettingsSchema
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.provider.BoundSharedResources
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.evalSharedSettings
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

/** No process-wide effective value: callers and agents must supply their own identity. */
public class PostgresUnifiedSettingsStore private constructor(private val database: PostgresDatabase) {
    public companion object {
        public suspend fun open(database: PostgresDatabase): PostgresUnifiedSettingsStore {
            withContext(database.ioDispatcher) { requireCloudSettingsSchema(database) }
            return PostgresUnifiedSettingsStore(database)
        }
    }

    public suspend fun read(caller: UserContext): SharedSettingsSnapshot =
        database.suspendTransaction { readSettings(caller) }

    /**
     * Reads a snapshot only when `(userRevision, tenantRevision)` differs from [seen] (User then Tenant).
     * Scoped to one collection of the same principal; a null result means only that neither revision changed.
     */
    public suspend fun readIfChanged(caller: UserContext, seen: Pair<Long, Long>?): SharedSettingsSnapshot? =
        database.suspendTransaction { readSettings(caller, seen) }

    public suspend fun bind(caller: UserContext): BoundSharedResources = database.suspendTransaction {
        val owner = ResourceOwner.User(caller.userId, caller.tenantId)
        bindResources(owner, readEffectiveSettings(caller), forWrite = false)
    }

    /** A missing row has revision zero. Null means another writer won the CAS. */
    public suspend fun compareAndSetUser(
        caller: UserContext,
        expectedUserRevision: Long,
        patch: SharedSettingsPatch,
        rejectedTenantContextDirs: List<String>,
        userCustomContextDirs: List<String>,
    ): SharedSettingsSnapshot? = database.suspendTransaction {
        val owner = ResourceOwner.User(caller.userId, caller.tenantId)
        validateWrite(caller, owner, expectedUserRevision, patch)
        if (saveUserSettings(owner, expectedUserRevision, patch, rejectedTenantContextDirs, userCustomContextDirs)) {
            readSettings(caller)
        } else null
    }

    public suspend fun compareAndSetTenant(
        caller: UserContext,
        expectedTenantRevision: Long,
        patch: SharedSettingsPatch,
        tenantContextDirs: List<String>,
    ): SharedSettingsSnapshot? = database.suspendTransaction {
        val owner = ResourceOwner.Tenant(caller.tenantId)
        validateWrite(caller, owner, expectedTenantRevision, patch)
        if (saveTenantSettings(owner, expectedTenantRevision, patch, tenantContextDirs)) readSettings(caller) else null
    }

    private fun JdbcTransaction.validateWrite(
        caller: UserContext, owner: ResourceOwner, expected: Long, patch: SharedSettingsPatch,
    ) {
        require(expected in 0 until Long.MAX_VALUE)
        requireResourceWrite(caller, owner)
        // Only the submitted layer is being written. An inherited dangling reference is not its dependency.
        bindResources(owner, evalSharedSettings(patch, SharedSettingsPatch()), forWrite = true).requireValidReferences()
    }
}
