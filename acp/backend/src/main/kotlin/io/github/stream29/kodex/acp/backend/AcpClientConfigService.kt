package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpConfigOptionCandidate
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.acp.contract.filterVisibleAcpOptions
import io.github.stream29.kodex.acp.contract.projectAcpCandidateOptions
import io.github.stream29.kodex.acp.contract.toReadOnlyCandidateView
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.env.protocol.AcpLocalProbeOutcome
import io.github.stream29.kodex.env.protocol.CwdEnvironmentMatch
import io.github.stream29.kodex.env.protocol.MaxAcpLocalProbeTimeoutMillis
import io.github.stream29.kodex.env.protocol.matchEnvironment
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canWriteBy
import io.github.stream29.kodex.identity.isDownwardClosedReference
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.identity.userContextElement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArraySet

/** Thrown when the remote environment hosting an ACP client is temporarily offline or disconnected. */
public class AcpEnvironmentOfflineException(
    public val environmentId: String,
    message: String = "Environment '$environmentId' is offline.",
    cause: Throwable? = null,
) : RecoverableTurnInterruptionException(message, cause)

public data class AcpEnvironmentDescriptor(
    public val environmentId: String,
    public val displayName: String,
    public val online: Boolean,
    public val owner: ResourceOwner,
    public val generation: Long? = null,
)

internal fun ResourceOwner.canBindEnvironment(environment: ResourceOwner): Boolean =
    environment != ResourceOwner.Platform && isDownwardClosedReference(environment)

internal fun AcpClientConfig.forCaller(caller: UserContext): AcpClientConfig? {
    val resource = owner ?: return null
    if (resource == ResourceOwner.Platform || !resource.isVisibleTo(caller)) return null
    return if (resource.canWriteBy(caller)) this else toReadOnlyCandidateView()
}

/** Live environment lookup and credential-free probe gateway. */
public interface AcpEnvironmentBridgeProvider {
    public fun listAcpEnvironments(): List<AcpEnvironmentDescriptor>
    public fun visibleEnvironments(caller: UserContext): List<AcpEnvironmentDescriptor> =
        listAcpEnvironments().filter { it.owner != ResourceOwner.Platform && it.owner.isVisibleTo(caller) }

    public fun resolveEnvironmentByName(caller: UserContext, name: String): AcpEnvironmentDescriptor? =
        when (val match = visibleEnvironments(caller).matchEnvironment(name, { it.environmentId }) { it.displayName }) {
            is CwdEnvironmentMatch.Unique -> match.environment
            else -> null
        }
    public fun resolveEnvironmentById(environmentId: String): AcpEnvironmentDescriptor?
    public fun observeEnvironments(): Flow<List<AcpEnvironmentDescriptor>> = emptyFlow()

    /** Runs an independent, short-lived, credential-free probe on the target environment. */
    public suspend fun probe(
        environmentId: String,
        command: String,
        args: List<String>,
        cwd: String?,
        timeoutMs: Long = MaxAcpLocalProbeTimeoutMillis,
    ): AcpLocalProbeOutcome
}

public fun AcpEnvironmentBridgeProvider.requireOnlineEnvironment(environmentId: String): AcpEnvironmentDescriptor {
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
    private val probe: suspend (CoroutineScope, AcpEnvironmentBridgeProvider, AcpClientConfig, String?) -> List<AcpConfigOption>,
) {
    private val catalogNonce = MutableStateFlow(1L)
    private val deletionListeners = CopyOnWriteArraySet<(String) -> Unit>()

    public fun onClientDeleted(listener: (String) -> Unit): AutoCloseable {
        deletionListeners.add(listener)
        return AutoCloseable { deletionListeners.remove(listener) }
    }

    public fun streamCatalogNonce(): Flow<Long> = catalogNonce.asStateFlow()

    public fun notifyCatalogChanged() {
        catalogNonce.update { it + 1L }
    }

    public fun listEnvironments(caller: UserContext): List<AcpEnvironmentSummary> =
        envProvider.visibleEnvironments(caller).map { AcpEnvironmentSummary(it.displayName, it.online) }

    public suspend fun listClientConfigs(caller: UserContext): List<AcpClientConfig> {
        val environments = envProvider.visibleEnvironments(caller).associateBy { it.environmentId }
        return store.listClientConfigs(caller).mapNotNull { config ->
            config.withEnvironment(environments[config.environmentId]).forCaller(caller)
        }
    }

    /** Internal launch path. Pass the executing agent's owner, not the user submitting the turn. */
    public suspend fun bindClientConfig(caller: UserContext, id: String): AcpClientConfig? =
        store.bindClientConfig(caller, id)

    public suspend fun getClientConfig(caller: UserContext, id: String): AcpClientConfig? =
        bindClientConfig(caller, id)?.let { it.withEnvironment(envProvider.resolveEnvironmentById(it.environmentId)) }
            ?.forCaller(caller)

    public suspend fun upsertClientConfig(
        caller: UserContext,
        owner: ResourceOwner,
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig {
        require(owner.canWriteBy(caller)) { "Cannot edit this ACP client." }
        require(name.isNotBlank() && command.isNotBlank()) { "ACP client name and command must not be blank." }
        require('\u0000' !in command && args.none { '\u0000' in it }) { "ACP command and args must not contain NUL." }
        val env = requireNotNull(envProvider.resolveEnvironmentById(environmentId)?.takeIf { owner.canBindEnvironment(it.owner) }) {
            "Unknown environment '$environmentId'."
        }
        currentCoroutineContext().ensureActive()
        var wrote = false
        val saved = try {
            val write: suspend () -> AcpClientConfig = {
                store.upsertClientConfig(caller, owner, id, name.trim(), environmentId, command, args, defaults)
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

    public suspend fun deleteClientConfig(caller: UserContext, owner: ResourceOwner, id: String): Boolean {
        require(owner.canWriteBy(caller)) { "Cannot delete this ACP client." }
        currentCoroutineContext().ensureActive()
        var deleted = false
        return try {
            val delete: suspend () -> Boolean = {
                store.deleteClientConfig(caller, owner, id).also { deleted = it }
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

    public suspend fun probeClientConfigOptions(caller: UserContext, id: String, cwd: String? = null): AcpClientConfig {
        require(cwd == null || cwd.isNotBlank()) { "ACP probe cwd must not be blank." }
        val config = requireNotNull(bindClientConfig(caller, id)?.takeIf { it.owner?.canWriteBy(caller) == true }) {
            "ACP client profile '$id' was not found."
        }
        check(config.withEnvironment(envProvider.resolveEnvironmentById(config.environmentId)).online) {
            "ACP client environment is offline."
        }
        val isAgy = isAgyCommand(config.command)
        // The transport reader belongs to the backend scope, not to the requesting coroutine.
        val probeScope = CoroutineScope(scope.coroutineContext + userContextElement(caller))
        val rawOptions = probe(probeScope, envProvider, config, cwd)
        val options = filterVisibleAcpConfigOptions(rawOptions, isAgy)
        val cached = store.cacheClientConfigOptions(caller, config, options)
            ?: error("ACP client launch settings changed during probing.")
        notifyCatalogChanged()
        return cached.withEnvironment(envProvider.resolveEnvironmentById(cached.environmentId))
    }

    public suspend fun cacheClientConfigOptions(
        caller: UserContext,
        observed: AcpClientConfig,
        options: List<AcpConfigOption>,
    ): AcpClientConfig? {
        if (observed.owner?.canWriteBy(caller) != true) return null
        val isAgy = isAgyCommand(observed.command)
        val visible = filterVisibleAcpConfigOptions(options, isAgy)
        val updated = store.cacheClientConfigOptions(caller, observed, visible)
        if (updated != null) notifyCatalogChanged()
        return updated
    }

    public suspend fun transferClientConfigScope(
        caller: UserContext,
        id: String,
        targetScope: ResourceScope,
    ): AcpClientScopeTransferResult {
        if (!caller.role.canManageTenant) return AcpClientScopeTransferResult.Forbidden
        val result = store.transferClientConfigScope(caller, id, targetScope)
        if (result is AcpClientScopeTransferResult.Transferred && result.changed) {
            notifyCatalogChanged()
        }
        return result
    }

    private fun AcpClientConfig.withEnvironment(candidate: AcpEnvironmentDescriptor?): AcpClientConfig {
        val env = candidate?.takeIf { it.environmentId == environmentId && owner?.canBindEnvironment(it.owner) == true }
        return copy(
            environmentName = env?.displayName.orEmpty(),
            online = env?.online == true,
            cachedConfigOptions = filterVisibleAcpConfigOptions(cachedConfigOptions, isAgyCommand(command)),
        )
    }
}

public fun isAgyCommand(command: String): Boolean = io.github.stream29.kodex.acp.contract.isAgyCommand(command)

public fun filterVisibleAcpConfigOptions(
    options: List<AcpConfigOption>,
    isAgy: Boolean,
): List<AcpConfigOption> =
    filterVisibleAcpOptions(options, isAgy)

/**
 * Validates requested resource [defaults] against the locked [existing] profile and [nextLaunchKey].
 *
 * - New profiles (`existing == null`) only accept empty [defaults] until options are probed.
 * - Removed keys (`existing.defaults.keys - defaults.keys`) are always allowed.
 * - When the launch key changes, added or changed entries are rejected instead of borrowing the old
 *   cache, and unchanged entries disabled by the new command (e.g. `mode` on `agy`) must be removed.
 * - When the launch key is unchanged, added or changed entries must match a visible selectable option
 *   and choice in [existing.cachedConfigOptions] after `agy` filtering. Untouched legacy entries stay
 *   allowed so operators can inspect and remove them individually.
 */
public fun validateAcpClientDefaults(
    existing: AcpClientConfig?,
    nextLaunchKey: AcpLaunchKey,
    defaults: Map<String, String>,
) {
    if (existing == null) {
        require(defaults.isEmpty()) {
            "Cannot set ACP client defaults before probing options; create the client with empty defaults and probe first."
        }
        return
    }
    val launchKeyChanged = existing.launchKey() != nextLaunchKey
    val isNextAgy = isAgyCommand(nextLaunchKey.command)
    val allowedOptionsById = if (launchKeyChanged) {
        emptyMap()
    } else {
        buildMap<String, AcpConfigOptionCandidate> {
            for (option in projectAcpCandidateOptions(existing.cachedConfigOptions, isNextAgy)) {
                if (option.id !in this) put(option.id, option)
            }
        }
    }
    for ((key, value) in defaults) {
        val isUnchanged = existing.defaults.containsKey(key) && existing.defaults[key] == value
        if (isUnchanged) {
            if (launchKeyChanged && isNextAgy && key == "mode") {
                throw IllegalArgumentException(
                    "Default option '$key' is disabled for agy clients; remove it before saving the new command.",
                )
            }
            continue
        }
        require(key.isNotBlank()) { "ACP default option key must not be blank." }
        require('\u0000' !in key && '\u0000' !in value) { "ACP default option '$key' must not contain NUL." }
        if (launchKeyChanged) {
            throw IllegalArgumentException(
                "Cannot add or change ACP default '$key' while changing launch settings; save the new launch settings and probe options first.",
            )
        }
        if (isNextAgy && key == "mode") {
            throw IllegalArgumentException("ACP default option 'mode' is disabled for agy clients.")
        }
        val option = allowedOptionsById[key] ?: throw IllegalArgumentException(
            if (allowedOptionsById.isEmpty()) {
                "No cached selectable options are available for this ACP client; probe options before setting default '$key'."
            } else {
                "ACP default option '$key' is not in the client's cached selectable options."
            },
        )
        require(option.options.any { it.value == value }) {
            "Value '$value' for ACP default option '$key' is not in the client's cached choices."
        }
    }
}
