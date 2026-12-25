package io.github.stream29.kodex.agentsession

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.chooseGemini
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.availableReasoningEfforts
import io.github.stream29.kodex.openai.availableServiceTiers
import io.github.stream29.kodex.openai.exactModelOrNull
import io.github.stream29.kodex.openai.normalizeEffort
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection as Rejection

public sealed interface AgentCreation {
    public data class Ready(
        public val settings: KodexAgentSettings,
        public val directory: DirectoryQuery,
    ) : AgentCreation

    public data class Rejected(public val reason: Rejection) : AgentCreation
}

/** Resolves creation from captured facts; host I/O only canonicalizes the resulting directory. */
public fun resolveAgentCreation(
    source: KodexAgentSettings?,
    defaults: KodexNewSessionSettings,
    requestedCwd: AgentCwd?,
    requestedProvider: AgentProviderSelection?,
    soleOnlineEnvironment: String?,
    acpConfig: AcpClientConfig?,
    catalog: ProviderCatalogEntry? = null,
): AgentCreation {
    val base = source?.cwd ?: (defaults.defaultEnvironmentId ?: soleOnlineEnvironment)
        ?.let { AgentCwd(it, "~") }
    val cwd = requestedCwd ?: base ?: return AgentCreation.Rejected(Rejection.EnvironmentRequired)
    val sameEnvironment = cwd.environmentId == base?.environmentId
    if (!sameEnvironment && !isAbsoluteOrHome(cwd.path)) return AgentCreation.Rejected(Rejection.InvalidDirectory)

    var acpFrozenDefaultModel: String? = null
    val provider = when (val config = selectProvider(source, defaults, requestedProvider)) {
        is AgentProviderConfig.Acp -> {
            val valid = resolveAcpClientBinding(config.clientConfigId, cwd.environmentId, acpConfig) as? AcpClientBinding.Valid
                ?: return AgentCreation.Rejected(Rejection.InvalidConfiguration)
            val sourceAcp = (source?.runner as? AgentRunnerSettings.Acp)
                ?.takeIf { it.providerConfig.clientConfigId == config.clientConfigId }
            acpFrozenDefaultModel = when {
                "model" in config.configOverrides -> null
                sourceAcp != null -> sourceAcp.frozenDefaultModel
                else -> valid.config.defaults["model"]
            }
            config
        }
        is AgentProviderConfig.Gemini -> {
            val entry = catalog?.takeIf { it.provider.id == config.providerId }
                ?: return AgentCreation.Rejected(Rejection.ProviderUnavailable)
            entry.chooseGemini(config.model, config.reasoningEffort) ?: return AgentCreation.Rejected(Rejection.InvalidConfiguration)
        }
        is AgentProviderSelection.Responses -> {
            val entry = catalog?.takeIf { config.providerId == null || it.provider.id == config.providerId }
                ?: return AgentCreation.Rejected(Rejection.ProviderUnavailable)
            val protocol = entry.provider.protocol.responsesProtocol
                ?: return AgentCreation.Rejected(Rejection.InvalidConfiguration)
            if (entry.provider.protocol == ProviderProtocol.DeepSeekResponses) {
                entry.chooseResponses(
                    model = config.model, reasoningEffort = config.reasoningEffort, serviceTier = config.serviceTier,
                )?.bind(entry.provider.id) ?: return AgentCreation.Rejected(Rejection.InvalidConfiguration)
            } else {
                val effort = protocol.normalizeEffort(config.reasoningEffort)
                val models = entry.baseModels
                val model = exactModelOrNull(models, config.model)
                if (config.model.value.isBlank() ||
                    effort !is ReasoningEffort.Known ||
                    (model == null && requestedProvider != null && models.isNotEmpty()) ||
                    (model != null && (
                        effort !in model.availableReasoningEfforts(protocol) ||
                            config.serviceTier !in model.availableServiceTiers(protocol)
                        ))
                ) {
                    return AgentCreation.Rejected(Rejection.InvalidConfiguration)
                }
                config.copy(reasoningEffort = effort).bind(entry.provider.id)
            }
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
    val runner = when (provider) {
        is AgentProviderConfig.Acp -> AgentRunnerSettings.Acp(provider, frozenDefaultModel = acpFrozenDefaultModel)
        else -> AgentRunnerSettings.fresh(provider)
    }
    return AgentCreation.Ready(
        KodexAgentSettings(
            cwd = cwd,
            runner = runner,
        ),
        DirectoryQuery(
            directoryPath,
            source?.cwd?.path.orEmpty().takeIf { sameEnvironment }.orEmpty(),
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
        is AgentProviderConfig.Gemini -> requested
        null -> when (inherited) {
            is AgentProviderConfig.Responses -> inherited.toSelection()
            is AgentProviderConfig.Acp -> inherited
            is AgentProviderConfig.Gemini -> inherited
            null -> defaults.providerConfig
        }
    }
}

public fun isAbsoluteOrHome(path: String): Boolean =
    path.startsWith('/') || path.startsWith("\\\\") ||
        path == "~" || path.startsWith("~/") || path.startsWith("~\\") ||
        (path.length >= 3 && path[0].isLetter() && path[1] == ':' && path[2] in "/\\")

/** Shared I/O adapter for roots and children; no allocation happens before the directory is validated. */
public class AgentCreationResolver(
    private val defaults: () -> KodexNewSessionSettings = { KodexNewSessionSettings() },
    private val resolveCatalog: suspend (String?) -> ProviderCatalogEntry? = { null },
    private val acpClientLookup: AcpClientConfigLookup? = null,
    private val environments: suspend () -> List<EnvironmentDescriptor> = { emptyList() },
    private val cwdValidator: CwdValidatorPort = CwdValidatorPort { _, query ->
        DirectoryValidationResult.Directory(query.path)
    },
) {
    internal suspend fun allocationRejection(settings: KodexAgentSettings): Rejection? {
        val config = settings.runner.providerConfig as? AgentProviderConfig.Gemini ?: return null
        val entry = resolveCatalog(config.providerId)?.takeIf { it.provider.id == config.providerId }
            ?: return Rejection.ProviderUnavailable
        return if (entry.chooseGemini(config.model, config.reasoningEffort) == config) null
        else Rejection.InvalidConfiguration
    }

    public suspend fun resolve(
        source: KodexAgentSettings?,
        cwd: AgentCwd?,
        provider: AgentProviderSelection?,
        conditions: CreationConditions? = null,
        isRoot: Boolean = false,
    ): AgentCreation {
        val defaults = defaults()
        if (conditions != null) {
            if (source == null) return AgentCreation.Rejected(Rejection.InvalidSource)
            conditions.mismatch(source.creationFacts(), defaults.providerConfig)?.let {
                return AgentCreation.Rejected(if (isRoot) Rejection.InvalidSource else it)
            }
        }
        val fallbackEnvironment = if (source == null && defaults.defaultEnvironmentId == null) {
            environments().filter { it.status == EnvironmentStatus.Online }.singleOrNull()?.environmentId?.value
        } else null
        val config = selectProvider(source, defaults, provider)
        val acp = (config as? AgentProviderConfig.Acp)?.let { acpClientLookup?.getClientConfig(it.clientConfigId) }
        val catalog = when (config) {
            is AgentProviderConfig.Acp -> null
            is AgentProviderConfig.Gemini -> resolveCatalog(config.providerId)
            is AgentProviderSelection.Responses ->
                if (config.providerId?.isBlank() == true) null else resolveCatalog(config.providerId)
        }
        val decision = resolveAgentCreation(
            source, defaults, cwd, provider, fallbackEnvironment, acp, catalog,
        )
        if (decision !is AgentCreation.Ready) return decision
        val target = decision.settings.cwd
        return when (val result = cwdValidator.validate(target.environmentId, decision.directory)) {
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
    agents.getAgentRecord(agentId) ?: return null
    return agents.getAgentStorage(agentId)?.getSettingsAtOrNull(Long.MAX_VALUE)
}

public data class CreationFacts(
    public val cwd: AgentCwd,
    public val provider: AgentProviderConfig,
)

/** Only dependencies of the caller's preselection, checked against the first service read. */
public class CreationConditions(
    private val borrowedEnvironmentId: String?,
    private val matchesSelection: ((AgentProviderConfig, AgentProviderSelection) -> Boolean)? = null,
) {
    internal fun mismatch(source: CreationFacts, defaultProvider: AgentProviderSelection): Rejection? = when {
        borrowedEnvironmentId != null && borrowedEnvironmentId != source.cwd.environmentId -> Rejection.InvalidDirectory
        matchesSelection?.invoke(source.provider, defaultProvider) == false -> Rejection.InvalidConfiguration
        else -> null
    }
}

internal fun KodexAgentSettings.creationFacts(): CreationFacts =
    CreationFacts(cwd, runner.providerConfig)
