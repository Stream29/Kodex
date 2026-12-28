package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.AcpRetirement
import io.github.stream29.kodex.agentruntime.contract.LiveAcpAttachment
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuationWithIndex
import io.github.stream29.kodex.identity.UserContext
import java.security.MessageDigest
import java.util.HexFormat
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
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
    public suspend fun captureProcess(agentId: AgentId): AcpProcessRetirement?
    public suspend fun closeAgent(agentId: AgentId) { captureProcess(agentId)?.action?.retire() }
}

public data class AcpObservedBinding(public val runner: AgentRunnerSettings.Acp, public val cursor: Continuation.Acp?)

public suspend fun KodexAgentStorage.readBindingForObservation(key: AcpBridgeKey): AcpObservedBinding? {
    suspend fun read(): AcpObservedBinding? {
        val frontier = currentMainTrackFrontier()
        if (frontier.mainTrackIndex == 0L) return null
        val settings = getLastCommitsIn(
            1L..frontier.mainTrackIndex, setOf(CommitType.SnapshotLlmSettings), limit = 1, expectedRevertClock = frontier.revertClock,
        ).lastOrNull()?.commit as? KodexAgentSettings ?: return null
        val runner = settings.runner as? AgentRunnerSettings.Acp ?: return null
        if (settings.cwd != key.cwd || runner.providerConfig.value.clientConfigId != key.clientConfigId) return null
        val active = latestActiveContinuationWithIndex(frontier.revertClock.value, frontier.mainTrackIndex)?.cursor
        val cursor = (active as? Continuation.Acp)?.takeIf { it.clientConfigId == key.clientConfigId && it.cwd == key.cwd }
        return AcpObservedBinding(runner, cursor)
    }
    return try { read() } catch (_: RevertClockMismatchException) { read() }
}

/** API-only adapter. No prompt handles, catalog watchers, process launches or idle timers. */
public class AcpBridgeQueries(
    private val directory: AcpBridgeDirectory,
    private val configService: AcpClientConfigService,
    private val ownerForAgent: suspend (AgentId) -> UserContext?,
    private val storageForAgent: suspend (AgentId) -> KodexAgentStorage,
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

    override suspend fun captureRetirement(agentId: AgentId): AcpRetirement =
        directory.captureProcess(agentId)?.action ?: AcpRetirement {}
    override suspend fun closeAgent(agentId: AgentId): Unit = directory.closeAgent(agentId)
    override suspend fun onEnvironmentDisconnected(envId: String, generation: Long): Unit = Unit
    override suspend fun close(): Unit = Unit
}
