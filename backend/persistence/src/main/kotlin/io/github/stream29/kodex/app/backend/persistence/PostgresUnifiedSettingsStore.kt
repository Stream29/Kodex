package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.app.backend.persistence.schema.requireCloudSettingsSchema
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.provider.BoundSharedResources
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.provider.selectedValue
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.evalSharedSettings
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

/** No process-wide effective value: callers and agents must supply their own identity. */
public class PostgresUnifiedSettingsStore private constructor(
    private val database: PostgresDatabase,
    private val providerManager: (() -> ProviderManager)?,
) {
    public companion object {
        /** Database-only hosts validate resources without a local search catalog. */
        public suspend fun open(database: PostgresDatabase): PostgresUnifiedSettingsStore =
            initialize(database, null)

        /** Catalog hosts supply the same live manager that uses this store for runtime binding. */
        public suspend fun open(
            database: PostgresDatabase,
            providerManager: () -> ProviderManager,
        ): PostgresUnifiedSettingsStore = initialize(database, providerManager)

        private suspend fun initialize(
            database: PostgresDatabase,
            providerManager: (() -> ProviderManager)?,
        ): PostgresUnifiedSettingsStore {
            withContext(database.ioDispatcher) { requireCloudSettingsSchema(database) }
            return PostgresUnifiedSettingsStore(database, providerManager)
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
    ): SharedSettingsSnapshot? = compareAndSet(
        caller, ResourceOwner.User(caller.userId, caller.tenantId), expectedUserRevision, patch,
    ) { owner, matches ->
        val rejected = rejectedTenantContextDirs.normalizedDirs()
        val custom = userCustomContextDirs.normalizedDirs()
        require(userLayerBytes(patch, rejected, custom) <= SharedSettingsLayerMaxBytes)
        matches && saveUserSettings(owner, expectedUserRevision, patch, rejected, custom)
    }

    public suspend fun compareAndSetTenant(
        caller: UserContext,
        expectedTenantRevision: Long,
        patch: SharedSettingsPatch,
        tenantContextDirs: List<String>,
    ): SharedSettingsSnapshot? = compareAndSet(
        caller, ResourceOwner.Tenant(caller.tenantId), expectedTenantRevision, patch,
    ) { owner, matches ->
        val dirs = tenantContextDirs.normalizedDirs()
        require(tenantLayerBytes(patch, dirs) <= SharedSettingsLayerMaxBytes)
        matches && saveTenantSettings(owner, expectedTenantRevision, patch, dirs)
    }

    private suspend fun <O : ResourceOwner> compareAndSet(
        caller: UserContext, owner: O, expected: Long, patch: SharedSettingsPatch,
        save: JdbcTransaction.(O, Boolean) -> Boolean,
    ): SharedSettingsSnapshot? {
        // Never wait for the manager's writes mutex while holding database locks.
        val searchId = patch.webSearchProvider.selectedValue
        val checkSearch = if (providerManager != null && searchId != null) {
            providerManager().prepareWebSearchCheck(caller, searchId)
        } else null
        return try {
            database.suspendTransaction {
                var afterCas: (() -> Unit)? = null
                val matches = validateWrite(caller, owner, expected, patch) { target ->
                    if (providerManager != null && searchId != null) afterCas = {
                        val validate = requireNotNull(checkSearch) { "Search provider unavailable." }
                        validate(readLockedSearchProvider(searchId, target))
                    }
                }
                if (!save(owner, matches)) return@suspendTransaction null
                // A model can disappear while the CAS waits on the settings row. Reject before commit.
                afterCas?.invoke()
                readSettings(caller)
            }
        } catch (failure: PostgresFailure) {
            if (checkSearch == null) throw failure
            throw failure.redactCredentials("Checking search provider")
        }
    }

    private fun JdbcTransaction.validateWrite(
        caller: UserContext, owner: ResourceOwner, expected: Long, patch: SharedSettingsPatch,
        onLockedSearch: (ResourceOwner) -> Unit,
    ): Boolean {
        require(expected in 0 until Long.MAX_VALUE)
        requireResourceWrite(caller, owner)
        // An early conflict skips resource locks, not the caller's canonical layer budget check.
        val old = readSettingsBaseline(owner, expected) ?: return false
        fun <T> SettingChoice<T>.changedFrom(previous: SettingChoice<T>): SettingChoice<T> =
            if (this is SettingChoice.Set && this != previous) this else SettingChoice.Unset

        val changes = SharedSettingsPatch(
            defaultEnvironment = patch.defaultEnvironment.changedFrom(old.defaultEnvironment),
            defaultRunner = patch.defaultRunner.changedFrom(old.defaultRunner),
            sessionTitle = patch.sessionTitle.changedFrom(old.sessionTitle),
            webSearchProvider = patch.webSearchProvider.changedFrom(old.webSearchProvider),
            imageProvider = patch.imageProvider.changedFrom(old.imageProvider),
        )
        bindResources(owner, evalSharedSettings(changes, SharedSettingsPatch()), forWrite = true, onLockedSearch = onLockedSearch)
            .requireValidReferences()
        return true
    }
}
