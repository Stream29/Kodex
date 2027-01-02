package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpOptionsRevision
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.AcpRetirement
import io.github.stream29.kodex.agentruntime.contract.LiveAcpAttachment
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.AcpSessionCursor
import io.github.stream29.kodex.agentstorage.contract.AcpSessionReader
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canAccessAgent
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.originalAgentCaller
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

public fun AcpLaunchKey.projectionHash(): String = HexFormat.of().formatHex(
    MessageDigest.getInstance("SHA-256").digest(Json.encodeToString(listOf(environmentId, command) + args).encodeToByteArray()),
)

@Serializable
public data class AcpConfigProjection(
    public val launchHash: String,
    public val clientConfigId: String,
    public val cwd: String,
    public val externalSessionId: String,
    public val options: List<AcpConfigOption>,
)

/**
 * Authoritative live ACP config projection paired with the real non-credential bridge instance ID
 * ([bridgeId], changing whenever the underlying bridge is replaced) and its positive per-bridge
 * monotonic revision ([configRev]) (§4.4).
 */
@Serializable
public data class AcpVersionedConfigProjection(
    public val bridgeId: String,
    public val configRev: Long,
    public val projection: AcpConfigProjection,
) {
    init {
        require(bridgeId.isNotBlank()) { "AcpVersionedConfigProjection.bridgeId must not be blank." }
        require(configRev > 0L) { "AcpVersionedConfigProjection.configRev must be positive, got $configRev." }
    }
}

public data class AcpProjectionWrite(
    public val bridgeId: String,
    public val attachment: LiveAcpAttachment,
    public val expectedAttachment: Long?,
    public val configRev: Long,
    public val config: AcpConfigProjection,
)

public data class AcpProcessRetirement(public val bridgeId: String, public val action: AcpRetirement)

/** Process ownership is shared by cloud workers; protocol state stays on the worker that opened it. */
public interface AcpBridgeDirectory {
    public suspend fun hasLiveBridge(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean
    public suspend fun currentLiveAttachment(
        agentId: AgentId, invocationId: String, envId: String, generation: Long,
    ): LiveAcpAttachment?
    public suspend fun publishAttachment(write: AcpProjectionWrite): Boolean
    public fun observeProjection(agentId: AgentId, environmentId: String): Flow<AcpConfigProjection?>

    /**
     * Observe the authoritative versioned ACP config projection `(bridgeId, configRev, projection)`
     * for [agentId] in [environmentId]. Emits `null` strictly when a live versioned projection
     * cannot be proven (absent/unattached bridge, unauthorized/offline environment, or transient
     * disconnect prior to re-acquisition); never fabricates `bridgeId` or `configRev` (§4.4).
     */
    public fun observeVersionedProjection(agentId: AgentId, environmentId: String): Flow<AcpVersionedConfigProjection?>

    public suspend fun captureProcess(agentId: AgentId): AcpProcessRetirement?
    public suspend fun closeAgent(agentId: AgentId) { captureProcess(agentId)?.action?.retire() }
}

public data class AcpObservedBinding(public val runner: AgentRunnerSettings.Acp, public val cursor: AcpSessionCursor?)

public suspend fun AcpSessionReader.readBindingForObservation(key: AcpBridgeKey): AcpObservedBinding? {
    suspend fun read(): AcpObservedBinding? {
        require(agentId == key.agentId)
        val cut = executionBoundary()
        val frontier = cut.frontier
        if (frontier.mainTrackIndex == 0L) return null
        val settings = getLastCommitsIn(
            1L..frontier.mainTrackIndex, setOf(CommitType.SnapshotLlmSettings), limit = 1, expectedRevertClock = frontier.revertClock,
        ).lastOrNull()?.commit as? KodexAgentSettings ?: return null
        val runner = settings.runner as? AgentRunnerSettings.Acp ?: return null
        if (settings.cwd != key.cwd || runner.providerConfig.value.clientConfigId != key.clientConfigId) return null
        val cursor = readAcpCursor(cut)?.takeIf { it.clientConfigId == key.clientConfigId && it.cwd == key.cwd }
        return AcpObservedBinding(runner, cursor)
    }
    return try { read() } catch (_: RevertClockMismatchException) { read() }
}

/** API-only adapter. No prompt handles, catalog watchers, process launches or idle timers. */
public class AcpBridgeQueries(
    private val directory: AcpBridgeDirectory,
    private val configService: AcpClientConfigService,
    private val ownerForAgent: suspend (AgentId) -> UserContext?,
    private val storageForAgent: suspend (AgentId) -> AcpSessionReader,
) : AcpBridgeRegistry {
    override suspend fun hasLiveBridge(agentId: AgentId, invocationId: String, envId: String, generation: Long): Boolean =
        directory.hasLiveBridge(agentId, invocationId, envId, generation)

    override suspend fun currentLiveAttachment(
        agentId: AgentId, invocationId: String, envId: String, generation: Long,
    ): LiveAcpAttachment? = directory.currentLiveAttachment(agentId, invocationId, envId, generation)

    override fun observeConfigOptions(key: AcpBridgeKey): Flow<List<AcpConfigOption>> = flow<List<AcpConfigOption>> {
        val storage = storageForAgent(key.agentId)
        directory.observeProjection(key.agentId, key.cwd.environmentId).collect { projection ->
            val launch = ownerForAgent(key.agentId)?.let { configService.bindClientConfig(it, key.clientConfigId) }
                ?.takeIf { it.environmentId == key.cwd.environmentId }?.launchKey()
            if (launch == null) {
                emit(emptyList())
                return@collect
            }
            val binding = storage.readBindingForObservation(key)
            val live = projection?.takeIf {
                it.clientConfigId == key.clientConfigId && it.cwd == key.cwd.path &&
                    it.launchHash == launch.projectionHash() && it.externalSessionId == binding?.cursor?.externalSessionId
            }
            val options = live?.options ?: binding?.runner?.lastKnownConfigOptions.orEmpty()
            emit(filterVisibleAcpConfigOptions(options, isAgyCommand(launch.command)))
        }
    }.distinctUntilChanged()

    override fun observeConfigOptionsRevision(key: AcpBridgeKey): Flow<AcpOptionsRevision> = flow {
        var lastBridgeId: String? = null
        var lastBridgeMaxRev = 0L
        emitAll(
            flow {
                val storage = storageForAgent(key.agentId)
                directory.observeVersionedProjection(key.agentId, key.cwd.environmentId).collect { versioned ->
                    val resolved = resolveConfigOptionsRevision(
                        key = key,
                        storage = storage,
                        versioned = versioned,
                        lastBridgeId = lastBridgeId,
                        lastBridgeMaxRev = lastBridgeMaxRev,
                    )
                    if (resolved is AcpOptionsRevision.Available) {
                        lastBridgeId = resolved.bridgeId
                        lastBridgeMaxRev = resolved.configRev
                    }
                    emit(resolved)
                }
            }.retryWhen { failure, _ ->
                if (failure is CancellationException || failure !is Exception) return@retryWhen false
                currentCoroutineContext().ensureActive()
                emit(AcpOptionsRevision.Unavailable)
                delay(RevisionRetryDelay)
                true
            },
        )
    }.distinctUntilChanged()

    private suspend fun resolveConfigOptionsRevision(
        key: AcpBridgeKey,
        storage: AcpSessionReader,
        versioned: AcpVersionedConfigProjection?,
        lastBridgeId: String?,
        lastBridgeMaxRev: Long,
    ): AcpOptionsRevision {
        val owner = ownerForAgent(key.agentId) ?: return AcpOptionsRevision.Unavailable
        val caller = currentUserOrNull()
        if (caller != null) {
            if (originalAgentCaller() != caller ||
                caller != owner ||
                !caller.canAccessAgent(owner, AgentAction.Personal)
            ) {
                return AcpOptionsRevision.Unavailable
            }
        }
        val binding = storage.readBindingForObservation(key) ?: return AcpOptionsRevision.Unbound
        val launch = configService.bindClientConfig(owner, key.clientConfigId)
            ?.takeIf { it.environmentId == key.cwd.environmentId }
            ?.launchKey()
            ?: return AcpOptionsRevision.Unavailable
        val cursor = binding.cursor ?: return AcpOptionsRevision.Unbound
        val live = versioned?.takeIf {
            it.bridgeId.isNotBlank() &&
                it.configRev > 0L &&
                it.projection.clientConfigId == key.clientConfigId &&
                it.projection.cwd == key.cwd.path &&
                it.projection.launchHash == launch.projectionHash() &&
                it.projection.externalSessionId == cursor.externalSessionId
        } ?: return AcpOptionsRevision.Unavailable
        if (lastBridgeId == live.bridgeId && live.configRev < lastBridgeMaxRev) {
            return AcpOptionsRevision.Unavailable
        }
        return AcpOptionsRevision.Available(
            bridgeId = live.bridgeId,
            configRev = live.configRev,
        )
    }

    override suspend fun captureRetirement(agentId: AgentId): AcpRetirement =
        directory.captureProcess(agentId)?.action ?: AcpRetirement {}
    override suspend fun closeAgent(agentId: AgentId): Unit = directory.closeAgent(agentId)
    override suspend fun onEnvironmentDisconnected(envId: String, generation: Long): Unit = Unit
    override suspend fun close(): Unit = Unit

    private companion object {
        val RevisionRetryDelay = 1.seconds
    }
}
