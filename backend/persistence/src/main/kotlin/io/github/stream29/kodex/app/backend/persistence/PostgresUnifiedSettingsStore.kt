package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.app.backend.persistence.schema.requireCloudSettingsSchema
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.provider.BoundSharedResources
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.provider.StoredProvider
import io.github.stream29.kodex.provider.selectedValue
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.evalSharedSettings
import io.github.stream29.kodex.rpc.models.requireSettingsDirectory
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
        rejectedTenantContextDirs: List<AgentCwd>,
        userCustomContextDirs: List<AgentCwd>,
    ): SharedSettingsSnapshot? = compareAndSet(
        caller = caller,
        owner = ResourceOwner.User(caller.userId, caller.tenantId),
        expected = expectedUserRevision,
        patch = patch,
        prepareLayer = {
            val rejected = rejectedTenantContextDirs.validatedDirs()
            val custom = userCustomContextDirs.validatedDirs()
            require(userLayerBytes(patch, rejected, custom) <= SharedSettingsLayerMaxBytes)
            PreparedLayer.User(rejected, custom)
        },
    ) { owner, layer ->
        layer as PreparedLayer.User
        saveUserSettings(owner, expectedUserRevision, patch, layer.rejected, layer.custom)
    }

    public suspend fun compareAndSetTenant(
        caller: UserContext,
        expectedTenantRevision: Long,
        patch: SharedSettingsPatch,
        tenantContextDirs: List<AgentCwd>,
    ): SharedSettingsSnapshot? = compareAndSet(
        caller = caller,
        owner = ResourceOwner.Tenant(caller.tenantId),
        expected = expectedTenantRevision,
        patch = patch,
        prepareLayer = {
            val dirs = tenantContextDirs.validatedDirs()
            require(tenantLayerBytes(patch, dirs) <= SharedSettingsLayerMaxBytes)
            PreparedLayer.Tenant(dirs)
        },
    ) { owner, layer ->
        layer as PreparedLayer.Tenant
        saveTenantSettings(owner, expectedTenantRevision, patch, layer.dirs)
    }

    private sealed interface PreparedLayer {
        data class User(val rejected: List<AgentCwd>, val custom: List<AgentCwd>) : PreparedLayer
        data class Tenant(val dirs: List<AgentCwd>) : PreparedLayer
    }

    private data class PreparedWrite(
        val layer: PreparedLayer,
        val checks: PreparedWriteChecks,
    )

    private data class PreparedWriteChecks(
        val checkSearch: Boolean,
        val checkRunner: Boolean,
        val checkTitle: Boolean,
    )

    private fun Recorded<LlmConfig, *>?.structuredOrNull(): LlmConfig.Structured? = when (this) {
        is Recorded.Current -> value as? LlmConfig.Structured
        is Recorded.Legacy, null -> null
    }

    private suspend fun <O : ResourceOwner> compareAndSet(
        caller: UserContext,
        owner: O,
        expected: Long,
        patch: SharedSettingsPatch,
        prepareLayer: () -> PreparedLayer,
        save: JdbcTransaction.(O, PreparedLayer) -> Boolean,
    ): SharedSettingsSnapshot? {
        // Never wait for the manager's writes mutex while holding database locks.
        val searchId = patch.webSearchProvider.selectedValue
        val runnerConfig = patch.defaultRunner.selectedValue.structuredOrNull()
        val titleConfig = patch.sessionTitle.selectedValue.structuredOrNull()
        val manager = if (providerManager != null && (searchId != null || runnerConfig != null || titleConfig != null)) {
            providerManager()
        } else null
        val checkSearch = if (manager != null && searchId != null) {
            manager.prepareWebSearchCheck(caller, searchId)
        } else null
        val checkRunner = if (manager != null && runnerConfig != null) {
            manager.prepareLlmCheck(caller, runnerConfig)
        } else null
        val checkTitle = if (manager != null && titleConfig != null) {
            if (titleConfig == runnerConfig) checkRunner else manager.prepareLlmCheck(caller, titleConfig)
        } else null
        return try {
            database.suspendTransaction {
                val lockedProviders = mutableMapOf<String, ResourceOwner>()
                val prepared = validateWrite(
                    caller = caller,
                    owner = owner,
                    expected = expected,
                    patch = patch,
                    prepareLayer = prepareLayer,
                    hasSearchManager = manager != null,
                    checkRunner = checkRunner,
                    checkTitle = checkTitle,
                ) { id, target ->
                    lockedProviders[id] = target
                } ?: return@suspendTransaction null
                if (!save(owner, prepared.layer)) return@suspendTransaction null
                // A model or provider basis can change while the CAS waits on the settings row. Reject before commit.
                val checks = prepared.checks
                val loaded = mutableMapOf<String, StoredProvider>()
                fun locked(id: String): StoredProvider = loaded.getOrPut(id) {
                    readLockedProvider(id, requireNotNull(lockedProviders[id]) { "Locked provider missing." })
                }
                if (checks.checkSearch) {
                    val validate = requireNotNull(checkSearch) { "Search provider unavailable." }
                    validate(locked(requireNotNull(searchId)))
                }
                if (checks.checkRunner) {
                    val validate = requireNotNull(checkRunner) { "Runner provider unavailable." }
                    validate(locked(requireNotNull(runnerConfig).providerId))
                }
                if (checks.checkTitle && !(checks.checkRunner && checkTitle === checkRunner)) {
                    val validate = requireNotNull(checkTitle) { "Title provider unavailable." }
                    validate(locked(requireNotNull(titleConfig).providerId))
                }
                readSettings(caller)
            }
        } catch (failure: PostgresFailure) {
            if (checkSearch == null && checkRunner == null && checkTitle == null) throw failure
            throw failure.redactCredentials("Checking provider")
        }
    }

    private fun JdbcTransaction.validateWrite(
        caller: UserContext,
        owner: ResourceOwner,
        expected: Long,
        patch: SharedSettingsPatch,
        prepareLayer: () -> PreparedLayer,
        hasSearchManager: Boolean,
        checkRunner: ((StoredProvider) -> Unit)?,
        checkTitle: ((StoredProvider) -> Unit)?,
        onLockedProvider: (String, ResourceOwner) -> Unit,
    ): PreparedWrite? {
        require(expected in 0 until Long.MAX_VALUE)
        requireResourceWrite(caller, owner)
        patch.defaultWorkspace.selectedValue?.let(::requireSettingsDirectory)
        // An early conflict skips resource locks, not the caller's canonical layer validation and budget check.
        val layer = prepareLayer()
        val old = readSettingsBaseline(owner, expected) ?: return null
        fun <T> SettingChoice<T>.changedFrom(previous: SettingChoice<T>): SettingChoice<T> =
            if (this is SettingChoice.Set && this != previous) this else SettingChoice.Unset

        val changedRunner = patch.defaultRunner.changedFrom(old.patch.defaultRunner)
        val changedTitle = patch.sessionTitle.changedFrom(old.patch.sessionTitle)
        val changedSearch = patch.webSearchProvider.changedFrom(old.patch.webSearchProvider)

        var needsRunnerCheck = false
        if (changedRunner is SettingChoice.Set) {
            val recorded = changedRunner.value
            require(recorded is Recorded.Current) { "Legacy defaultRunner entries may only pass through unchanged." }
            when (val config = recorded.value) {
                is LlmConfig.Structured -> {
                    requireNotNull(checkRunner) { "Runner provider unavailable." }
                    needsRunnerCheck = true
                }
                is LlmConfig.Acp -> {
                    require(config.overrides.all { (key, value) ->
                        key.isNotBlank() && '\u0000' !in key && value.isNotBlank() && '\u0000' !in value
                    }) { "ACP config overrides must have non-blank keys and values." }
                }
            }
        }
        var needsTitleCheck = false
        if (changedTitle is SettingChoice.Set) {
            val recorded = changedTitle.value
            require(recorded is Recorded.Current) { "Legacy sessionTitle entries may only pass through unchanged." }
            requireNotNull(checkTitle) { "Title provider unavailable." }
            needsTitleCheck = true
        }

        val addedDirs: List<AgentCwd>
        val addedRejected: List<AgentCwd>
        when (layer) {
            is PreparedLayer.User -> {
                val userOld = old as SettingsLayerBaseline.User
                val oldCustom = userOld.userCustomContextDirs.toSet()
                val oldRejected = userOld.rejectedTenantContextDirs.toSet()
                addedDirs = layer.custom.filter { it !in oldCustom }
                addedRejected = layer.rejected.filter { it !in oldRejected }
            }
            is PreparedLayer.Tenant -> {
                val tenantOld = old as SettingsLayerBaseline.Tenant
                val oldDirs = tenantOld.tenantContextDirs.toSet()
                addedDirs = layer.dirs.filter { it !in oldDirs }
                addedRejected = emptyList()
            }
        }

        val changes = SharedSettingsPatch(
            defaultWorkspace = patch.defaultWorkspace.changedFrom(old.patch.defaultWorkspace),
            defaultRunner = changedRunner,
            sessionTitle = changedTitle,
            webSearchProvider = changedSearch,
            imageProvider = patch.imageProvider.changedFrom(old.patch.imageProvider),
        )
        bindResources(
            owner = owner,
            settings = evalSharedSettings(changes, SharedSettingsPatch()),
            forWrite = true,
            extraEnvironmentIds = addedDirs.map { it.environmentId },
            onLockedProvider = onLockedProvider,
        ).requireValidReferences()
        if (owner is ResourceOwner.User) {
            requireTenantContextDirsContain(owner, addedRejected)
        }
        return PreparedWrite(
            layer = layer,
            checks = PreparedWriteChecks(
                checkSearch = hasSearchManager && changedSearch is SettingChoice.Set,
                checkRunner = needsRunnerCheck,
                checkTitle = needsTitleCheck,
            ),
        )
    }
}
