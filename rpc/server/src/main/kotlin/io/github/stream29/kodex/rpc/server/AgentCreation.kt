package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.availableReasoningEfforts
import io.github.stream29.kodex.openai.availableServiceTiers
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection as Rejection
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal sealed interface AgentCreation {
    data class Ready(val settings: KodexAgentSettings, val directory: DirectoryQuery) : AgentCreation
    data class Rejected(val reason: Rejection) : AgentCreation
}

/** Resolves creation from captured facts; host I/O only canonicalizes the resulting directory. */
internal fun resolveAgentCreation(
    source: KodexAgentSettings?,
    defaults: KodexNewSessionSettings,
    requestedCwd: AgentCwd?,
    requestedProvider: AgentProviderSelection?,
    requestedInputMode: RequestUserInputMode?,
    soleOnlineEnvironment: String?,
    acpConfig: AcpClientConfig?,
    responsesProviderId: String?,
    models: List<ModelInfo>,
): AgentCreation {
    val base = source?.cwd ?: (defaults.defaultEnvironmentId ?: soleOnlineEnvironment)
        ?.let { AgentCwd(it, "~") }
    val cwd = requestedCwd ?: base ?: return AgentCreation.Rejected(Rejection.EnvironmentRequired)
    val sameEnvironment = cwd.environmentId == base?.environmentId
    if (!sameEnvironment && !isAbsoluteOrHome(cwd.path)) return AgentCreation.Rejected(Rejection.InvalidDirectory)

    val provider = when (val config = selectProvider(source, defaults, requestedProvider)) {
        is AgentProviderConfig.Acp -> {
            if (acpConfig?.id != config.clientConfigId || acpConfig.environmentId != cwd.environmentId) {
                return AgentCreation.Rejected(Rejection.InvalidConfiguration)
            }
            if (requestedProvider == null && source != null) config
            else config.copy(configOverrides = acpConfig.defaults + config.configOverrides)
        }
        is AgentProviderSelection.Responses -> {
            val id = responsesProviderId ?: return AgentCreation.Rejected(Rejection.ProviderUnavailable)
            val model = models.firstOrNull { it.slug == config.model }
            val availableEfforts = model?.availableReasoningEfforts().orEmpty()
            if (config.model.value.isBlank() ||
                config.reasoningEffort !is ReasoningEffort.Known ||
                (model == null && requestedProvider != null && models.isNotEmpty()) ||
                (model != null && (
                    (availableEfforts.isNotEmpty() && config.reasoningEffort !in availableEfforts) ||
                        config.serviceTier !in model.availableServiceTiers()
                    ))
            ) {
                return AgentCreation.Rejected(Rejection.InvalidConfiguration)
            }
            config.bind(id)
        }
    }
    val directoryPath = if (
        source == null && sameEnvironment && base.path == "~" &&
        cwd.path != "~" && !isAbsoluteOrHome(cwd.path)
    ) {
        if (cwd.path == ".") "~" else "~/${cwd.path}"
    } else {
        cwd.path
    }
    return AgentCreation.Ready(
        KodexAgentSettings(
            cwd = cwd,
            runner = AgentRunnerSettings.fresh(provider),
            requestUserInputMode = requestedInputMode ?: source?.requestUserInputMode ?: defaults.requestUserInputMode,
        ),
        DirectoryQuery(
            directoryPath,
            source?.cwd?.path.orEmpty().takeIf { sameEnvironment }.orEmpty(),
            cwd.environmentId,
        ),
    )
}

private fun selectProvider(
    source: KodexAgentSettings?,
    defaults: KodexNewSessionSettings,
    requested: AgentProviderSelection?,
): AgentProviderSelection {
    val inherited = source?.runner?.providerConfig
    return when (requested) {
        is AgentProviderSelection.Responses -> {
            if (requested.providerId != null) requested
            else requested.copy(providerId = (inherited as? AgentProviderConfig.Responses)?.providerId
                ?: (defaults.providerConfig as? AgentProviderSelection.Responses)?.providerId)
        }
        is AgentProviderConfig.Acp -> requested
        null -> when (inherited) {
            is AgentProviderConfig.Responses -> inherited.toSelection()
            is AgentProviderConfig.Acp -> inherited
            null -> defaults.providerConfig
        }
    }
}

internal fun isAbsoluteOrHome(path: String): Boolean =
    path.startsWith('/') || path.startsWith("\\\\") ||
        path == "~" || path.startsWith("~/") || path.startsWith("~\\") ||
        (path.length >= 3 && path[0].isLetter() && path[1] == ':' && path[2] in "/\\")

/** Shared I/O adapter for roots and children; no allocation happens before the directory is validated. */
internal class AgentCreationResolver(
    private val defaults: () -> KodexNewSessionSettings = { KodexNewSessionSettings() },
    private val resolveResponsesProvider: suspend (String?) -> String? = { it },
    private val acpService: AcpClientConfigService? = null,
    private val environments: suspend () -> List<EnvironmentDescriptor> = { emptyList() },
    private val validateDirectory: suspend (String, DirectoryQuery) -> DirectoryValidationResult? =
        { _, query -> DirectoryValidationResult.Directory(query.path) },
) {
    suspend fun resolve(
        source: KodexAgentSettings?,
        cwd: AgentCwd?,
        provider: AgentProviderSelection?,
        mode: RequestUserInputMode?,
        models: (String?) -> List<ModelInfo>,
    ): AgentCreation {
        val defaults = defaults()
        val fallbackEnvironment = if (source == null && defaults.defaultEnvironmentId == null) {
            environments().filter { it.status == EnvironmentStatus.Online }.singleOrNull()?.environmentId?.value
        } else null
        val config = selectProvider(source, defaults, provider)
        val acp = (config as? AgentProviderConfig.Acp)?.let { acpService?.getClientConfig(it.clientConfigId) }
        val providerId = (config as? AgentProviderSelection.Responses)?.let {
            if (it.providerId?.isBlank() == true) null else resolveResponsesProvider(it.providerId)
        }
        val decision = resolveAgentCreation(
            source, defaults, cwd, provider, mode, fallbackEnvironment, acp,
            providerId, providerId?.let(models).orEmpty(),
        )
        if (decision !is AgentCreation.Ready) return decision
        val target = decision.settings.cwd
        return when (val result = validateDirectory(target.environmentId, decision.directory)) {
            is DirectoryValidationResult.Directory -> decision.copy(settings = decision.settings.copy(cwd = target.copy(path = result.path)))
            is DirectoryValidationResult.Failure -> AgentCreation.Rejected(result.reason.toSpawnRejection())
            null -> AgentCreation.Rejected(Rejection.EnvironmentOffline)
        }
    }
}

private fun DirectoryQueryFailure.toSpawnRejection(): Rejection = when (this) {
    DirectoryQueryFailure.EnvironmentRequired -> Rejection.EnvironmentRequired
    DirectoryQueryFailure.UnknownEnvironment -> Rejection.UnknownEnvironment
    DirectoryQueryFailure.EnvironmentOffline -> Rejection.EnvironmentOffline
    DirectoryQueryFailure.EnvironmentRevoked -> Rejection.EnvironmentRevoked
    else -> Rejection.InvalidDirectory
}

internal suspend fun readCreationSource(agents: AgentReadService, agentId: AgentId): KodexAgentSettings? {
    val record = agents.getAgentRecord(agentId) ?: return null
    if (record.completed) return null
    return agents.getAgentStorage(agentId)?.getSettingsAtOrNull(Int.MAX_VALUE)
}

internal data class CreationFacts(
    val cwd: AgentCwd,
    val provider: AgentProviderConfig,
    val inputMode: RequestUserInputMode,
)

internal fun KodexAgentSettings.creationFacts(): CreationFacts =
    CreationFacts(cwd, runner.providerConfig, requestUserInputMode)

/** The atomic child allocation writes snapshot zero directly. */
@OptIn(ExperimentalUuidApi::class)
internal fun KodexAgentSettings.withFreshHistoryIdentity(): KodexAgentSettings {
    val window = Uuid.generateV7().toString()
    return copy(
        threadId = Uuid.generateV7().toString(), turnId = Uuid.generateV7().toString(),
        windowNumber = 0, firstWindowId = window, previousWindowId = null, windowId = window,
    )
}
