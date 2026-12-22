package io.github.stream29.kodex.acp.backend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.acp.contract.AcpTransport
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.CwdEnvironmentMatch
import io.github.stream29.kodex.env.protocol.matchEnvironment
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArraySet

private val AcpClientConfigLogger = KotlinLogging.logger {}
private const val ProbeTotalTimeoutMs = 25_000L
private const val ProbeCloseSessionTimeoutMs = 2_000L

public data class AcpEnvironmentDescriptor(
    public val environmentId: String,
    public val displayName: String,
    public val online: Boolean,
    public val generation: Long? = null,
)

/** Live environment lookup and transport factory. */
public interface AcpEnvironmentBridgeProvider {
    public fun listAcpEnvironments(): List<AcpEnvironmentDescriptor>
    public fun resolveEnvironmentByName(name: String): AcpEnvironmentDescriptor? =
        when (val match = listAcpEnvironments().matchEnvironment(name, { it.environmentId }) { it.displayName }) {
            is CwdEnvironmentMatch.Unique -> match.environment
            else -> null
        }
    public fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor?
    public fun observeEnvironments(): Flow<List<AcpEnvironmentDescriptor>> = emptyFlow()
    public suspend fun openTransport(
        environmentId: String,
        command: String,
        args: List<String>,
        agentId: AgentId? = null,
    ): Pair<Long, AcpTransport>

    /** An agent-bound launch can supply the exact invocation that owns the new process. */
    public suspend fun openTransport(
        environmentId: String,
        command: String,
        args: List<String>,
        agentId: AgentId,
        invocationId: String,
    ): Pair<Long, AcpTransport> = openTransport(environmentId, command, args, agentId)
}

internal fun AcpEnvironmentBridgeProvider.requireOnlineEnvironment(environmentId: String): AcpEnvironmentDescriptor {
    val env = resolveEnvironmentById(environmentId)
    if (env?.online == true) return env
    throw AcpEnvironmentOfflineException(
        environmentId,
        "Environment '${env?.displayName ?: environmentId}' is offline.",
    )
}

/**
 * Operator-facing service for ACP client profiles (`acp_client_configs`), environment discovery,
 * and option probing.
 */
public class AcpClientConfigService(
    private val scope: CoroutineScope,
    private val store: AcpClientConfigStore,
    private val envProvider: AcpEnvironmentBridgeProvider,
    private val usageCoordinator: AcpClientConfigUsageCoordinator? = null,
) {
    private val catalogNonce = MutableStateFlow(1L)
    private val deletionListeners = CopyOnWriteArraySet<(String) -> Unit>()

    internal fun onClientDeleted(listener: (String) -> Unit): AutoCloseable {
        deletionListeners.add(listener)
        return AutoCloseable { deletionListeners.remove(listener) }
    }

    public fun streamCatalogNonce(): Flow<Long> = catalogNonce.asStateFlow()

    public fun notifyCatalogChanged() {
        catalogNonce.update { it + 1L }
    }

    public fun listEnvironments(): List<AcpEnvironmentSummary> =
        envProvider.listAcpEnvironments().map { AcpEnvironmentSummary(it.displayName, it.online) }

    public suspend fun listClientConfigs(): List<AcpClientConfig> {
        val environments = envProvider.listAcpEnvironments().associateBy { it.environmentId }
        return store.listClientConfigs().map { it.withEnvironment(environments[it.environmentId]) }
    }

    /** Looks up the registration independently of daemon availability. */
    public suspend fun getClientConfig(id: String): AcpClientConfig? = store.getClientConfig(id)

    public suspend fun upsertClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig {
        require(name.isNotBlank() && command.isNotBlank()) { "ACP client name and command must not be blank." }
        require('\u0000' !in command && args.none { '\u0000' in it }) { "ACP command and args must not contain NUL." }
        val env = envProvider.resolveEnvironmentById(environmentId)
        if (env == null) {
            val existingId = id?.takeIf(String::isNotBlank)
            if (existingId != null) {
                val existing = store.getClientConfig(existingId)
                if (existing != null && existing.environmentId != environmentId) {
                    throw acpEnvironmentChangeConflict(existingId)
                }
            }
            throw IllegalArgumentException("Unknown environment '$environmentId'.")
        }
        currentCoroutineContext().ensureActive()
        var wrote = false
        val saved = try {
            val write: suspend () -> AcpClientConfig = {
                store.upsertClientConfig(id, name.trim(), environmentId, command, args, defaults)
                    .also { wrote = true }
            }
            if (usageCoordinator != null) {
                usageCoordinator.upsertAndEvict(write)
            } else {
                withContext(NonCancellable) { write() }
            }
        } finally {
            if (wrote) notifyCatalogChanged()
        }
        return saved.withEnvironment(env)
    }

    public suspend fun deleteClientConfig(id: String): Boolean {
        currentCoroutineContext().ensureActive()
        var deleted = false
        return try {
            val delete: suspend () -> Boolean = {
                store.deleteClientConfig(id).also { deleted = it }
            }
            if (usageCoordinator != null) {
                usageCoordinator.deleteAndEvict(id, delete)
            } else {
                withContext(NonCancellable) { delete() }
            }
        } finally {
            if (deleted) {
                notifyCatalogChanged()
                deletionListeners.forEach { it(id) }
            }
        }
    }

    public suspend fun probeClientConfigOptions(id: String, cwd: String? = null): AcpClientConfig {
        require(cwd == null || cwd.isNotBlank()) { "ACP probe cwd must not be blank." }
        val config = requireNotNull(getClientConfig(id)) { "ACP client profile '$id' was not found." }
        check(envProvider.resolveEnvironmentById(config.environmentId)?.online == true) {
            "ACP client environment is offline."
        }
        val isAgy = isAgyCommand(config.command)
        val rawOptions = try {
            withTimeoutOrNull(ProbeTotalTimeoutMs) {
                val (_, transport) = envProvider.openTransport(config.environmentId, config.command, config.args)
                AcpV1Bridge(scope, transport).use { bridge ->
                    val opened = bridge.newSession(cwd ?: "/tmp")
                    val catalogFailure = if (isAgy) {
                        checkAgyCatalogForProbe(config, opened.externalSessionId, bridge.observedConfigOptions(opened.externalSessionId))
                    } else {
                        null
                    }
                    if (catalogFailure != null) {
                        try {
                            val closed = withTimeoutOrNull(ProbeCloseSessionTimeoutMs) {
                                bridge.closeSession(opened.externalSessionId)
                                true
                            }
                            if (closed == null) {
                                AcpClientConfigLogger.debug {
                                    "Timed out closing probe ACP session '${opened.externalSessionId}' after empty catalog."
                                }
                                bridge.closeWithCause(urgent = true)
                            }
                        } catch (cancelled: CancellationException) {
                            if (!currentCoroutineContext().isActive) {
                                cancelled.addSuppressed(catalogFailure)
                                throw cancelled
                            }
                            catalogFailure.addSuppressed(cancelled)
                        } catch (cleanup: Throwable) {
                            if (cleanup !== catalogFailure) catalogFailure.addSuppressed(cleanup)
                        }
                        throw catalogFailure
                    }
                    try {
                        val closed = withTimeoutOrNull(ProbeCloseSessionTimeoutMs) {
                            bridge.closeSession(opened.externalSessionId)
                            true
                        }
                        if (closed == null) {
                            AcpClientConfigLogger.warn {
                                "Timed out closing probe ACP session '${opened.externalSessionId}' after $ProbeCloseSessionTimeoutMs ms; returning observed config options."
                            }
                            bridge.closeWithCause(urgent = true)
                        }
                    } catch (cancelled: CancellationException) {
                        if (!currentCoroutineContext().isActive) throw cancelled
                        AcpClientConfigLogger.debug(cancelled) {
                            "Probe closeSession cancelled for '${opened.externalSessionId}'; returning observed config options."
                        }
                    } catch (cleanup: Throwable) {
                        AcpClientConfigLogger.debug(cleanup) {
                            "Probe closeSession failed for '${opened.externalSessionId}'; returning observed config options."
                        }
                    }
                    opened.configOptions
                }
            }
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw IllegalStateException(
                "ACP client probe timed out for client '${config.id}' on environment '${config.environmentId}': " +
                    formatMcpDiagnostic(timeout).withoutNul(),
                timeout,
            )
        } ?: run {
            currentCoroutineContext().ensureActive()
            error("ACP client probe timed out for client '${config.id}' on environment '${config.environmentId}'.")
        }
        val options = filterVisibleAcpConfigOptions(rawOptions, isAgy)
        val cached = store.cacheClientConfigOptions(config, options)
            ?: error("ACP client launch settings changed during probing.")
        notifyCatalogChanged()
        return cached.withEnvironment(envProvider.resolveEnvironmentById(cached.environmentId))
    }

    public suspend fun cacheClientConfigOptions(
        observed: AcpClientConfig,
        options: List<AcpConfigOption>,
    ): AcpClientConfig? {
        val isAgy = isAgyCommand(observed.command)
        val visible = filterVisibleAcpConfigOptions(options, isAgy)
        if (isAgy && inspectAgyModelCatalog(visible).isEmptyCatalog) return null
        val updated = store.cacheClientConfigOptions(observed, visible)
        if (updated != null) notifyCatalogChanged()
        return updated
    }

    private fun AcpClientConfig.withEnvironment(env: AcpEnvironmentDescriptor?): AcpClientConfig =
        copy(
            environmentName = env?.displayName.orEmpty(),
            online = env?.online == true,
            cachedConfigOptions = filterVisibleAcpConfigOptions(cachedConfigOptions, isAgyCommand(command)),
        )
}

public fun isAgyCommand(command: String): Boolean = io.github.stream29.kodex.acp.contract.isAgyCommand(command)

public fun filterVisibleAcpConfigOptions(
    options: List<AcpConfigOption>,
    isAgy: Boolean,
): List<AcpConfigOption> =
    if (isAgy) options.filterNot { it.id == "mode" } else options
