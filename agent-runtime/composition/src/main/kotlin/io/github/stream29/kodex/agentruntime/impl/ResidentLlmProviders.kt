package io.github.stream29.kodex.agentruntime.impl

import io.github.oshai.kotlinlogging.KLogger
import io.github.stream29.kodex.agentruntime.contract.AgentLlmProviderRegistry
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One Responses provider per runtime, and one ACP provider per resident workspace/client binding. */
internal class ResidentLlmProviders(
    private val state: KodexAgentState,
    private val dependencies: KodexAgentDependencies,
    private val responses: AgentLlmProvider,
    private val logger: KLogger,
) : AgentLlmProviderRegistry {
    private data class AcpBinding(val cwd: AgentCwd, val clientConfigId: String)

    private val lock = Mutex()
    private val acp = mutableMapOf<AcpBinding, AgentLlmProvider>()
    private var closed = false
    private val selected = MutableStateFlow<AgentLlmProvider?>(null)
    val currentProvider = selected.asStateFlow()

    override suspend fun resolve(cwd: AgentCwd, providerConfig: AgentProviderConfig): AgentLlmProvider? =
        lock.withLock { resolveLocked(cwd, providerConfig) }

    suspend fun current(): AgentLlmProvider? = lock.withLock { selectCurrentLocked() }

    private suspend fun selectCurrentLocked(): AgentLlmProvider? {
        val index = state.storage.latestIndex()
        val settings = index.takeIf { it >= 0 }?.let { state.storage.getSettingsAt(it) }
        return settings?.let { resolveLocked(it.cwd, it.runner.providerConfig) }.also { selected.value = it }
    }

    private suspend fun resolveLocked(cwd: AgentCwd, config: AgentProviderConfig): AgentLlmProvider? {
        if (closed) return null
        return when (config) {
            is AgentProviderConfig.Responses -> responses
            is AgentProviderConfig.Acp -> {
                val key = AcpBinding(cwd, config.clientConfigId)
                acp[key] ?: dependencies.acpProviderFactory?.create(state, state.agentId, cwd, config, dependencies)
                    ?.also { acp[key] = it }
            }
        }
    }

    /** Reconcile resident bindings after a switch (including rejected or interrupted switches). */
    suspend fun retireInactive() = withContext(NonCancellable) {
        lock.withLock {
            if (closed) return@withLock
            val index = state.storage.latestIndex()
            val settings = index.takeIf { it >= 0 }?.let { state.storage.getSettingsAt(it) }
            val config = settings?.runner?.providerConfig as? AgentProviderConfig.Acp
            val active = if (config != null) AcpBinding(settings.cwd, config.clientConfigId) else null
            selected.value = if (active == null) settings?.let { responses } else acp[active]
            val retired = acp.keys.filter { it != active }
            for (key in retired) closeProvider(checkNotNull(acp.remove(key)))
        }
    }

    suspend fun onEnvironmentDisconnected(environmentId: String, generation: Long) {
        val providers = lock.withLock { listOf(responses) + acp.values }
        for (provider in providers) {
            try {
                provider.onEnvironmentDisconnected(environmentId, generation)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn(failure) { "Provider environment-disconnect notification failed." }
            }
        }
    }

    suspend fun closeAcp() = withContext(NonCancellable) {
        lock.withLock { closeAcpLocked() }
    }

    suspend fun close() = withContext(NonCancellable) {
        lock.withLock {
            if (closed) return@withLock
            closed = true
            selected.value = null
            closeAcpLocked()
            closeProvider(responses)
        }
    }

    private suspend fun closeAcpLocked() {
        val providers = acp.values.toList()
        if (providers.any { it === selected.value }) selected.value = null
        acp.clear()
        providers.forEach { closeProvider(it) }
    }

    private suspend fun closeProvider(provider: AgentLlmProvider) {
        try {
            provider.close()
        } catch (failure: Exception) {
            logger.warn(failure) { "Provider close failed." }
        }
    }
}
