@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/** In-memory [AcpClientConfigStore] for tests. */
public class InMemoryAcpClientConfigStore(
    private val hasActiveSessionReference: (String) -> Boolean = { false },
) : AcpClientConfigStore {
    private val mutex = Mutex()
    private val configs = linkedMapOf<String, AcpClientConfig>()

    override suspend fun listClientConfigs(): List<AcpClientConfig> = mutex.withLock {
        configs.values.sortedWith(compareBy<AcpClientConfig> { it.name }.thenBy { it.id })
    }

    override suspend fun getClientConfig(id: String): AcpClientConfig? = mutex.withLock {
        configs[id]
    }

    override suspend fun upsertClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig = mutex.withLock {
        val resolvedId = clientConfigIdOrNew(id)
        val existing = configs[resolvedId]
        if (existing != null && existing.environmentId != environmentId) {
            throw acpEnvironmentChangeConflict(resolvedId)
        }
        val nextArgs = args.toList()
        val sameLaunchKey = existing != null && existing.launchKey() == AcpLaunchKey(environmentId, command, nextArgs)
        val next = AcpClientConfig(
            id = resolvedId,
            name = name,
            environmentId = environmentId,
            command = command,
            args = nextArgs,
            defaults = defaults.toMap(),
            cachedConfigOptions = if (sameLaunchKey) existing.cachedConfigOptions.toList() else emptyList(),
            updatedAt = Clock.System.now(),
        )
        configs[resolvedId] = next
        next
    }

    override suspend fun deleteClientConfig(id: String): Boolean = mutex.withLock {
        if (hasActiveSessionReference(id)) {
            throw AcpClientConfigConflict(
                "The ACP client configuration is still referenced by an existing Agent (including archived Sessions and completed subagents). Switch its configuration or delete the owning Session first.",
            )
        }
        configs.remove(id) != null
    }

    override suspend fun cacheClientConfigOptions(
        observed: AcpClientConfig,
        options: List<AcpConfigOption>,
    ): AcpClientConfig? = mutex.withLock {
        val existing = configs[observed.id] ?: return@withLock null
        if (existing.launchKey() != observed.launchKey()) {
            return@withLock null
        }
        val updated = existing.copy(
            cachedConfigOptions = options.toList(),
            updatedAt = Clock.System.now(),
        )
        configs[observed.id] = updated
        updated
    }
}
