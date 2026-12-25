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
import io.github.stream29.kodex.app.settings.contract.chooseGemini
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.app.settings.contract.exactCatalogRow
import io.github.stream29.kodex.app.settings.contract.isLlmCatalogConnected
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.openai.ModelCatalogRowSource
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection as Rejection

public data class CreationCatalogHandle(
    public val entry: ProviderCatalogEntry,
    public val catalogIdentity: Any,
)

public sealed interface AgentCreation {
    public data class Ready(
        public val settings: KodexAgentSettings,
        public val directory: DirectoryQuery,
    ) : AgentCreation {
        internal var catalogIdentity: Any? = null
            private set
        internal var rowSource: ModelCatalogRowSource? = null
            private set

        internal fun withCatalogProvenance(
            catalogIdentity: Any?,
            rowSource: ModelCatalogRowSource?,
        ): Ready = copy().also {
            it.catalogIdentity = catalogIdentity
            it.rowSource = rowSource
        }
    }

    public data class Rejected(public val reason: Rejection) : AgentCreation
}

/** Resolves creation from captured facts; host I/O only canonicalizes the resulting directory. */
public fun resolveAgentCreation(
    source: KodexAgentSettings?,
    defaults: KodexNewSessionSettings,
    requestedCwd: AgentCwd?,
    requestedProvider: AgentProviderSelection?,
    acpConfig: AcpClientConfig?,
    catalog: ProviderCatalogEntry? = null,
): AgentCreation {
    val base = source?.cwd ?: defaults.defaultEnvironmentId?.let { AgentCwd(it, "~") }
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
            val entry = catalog?.takeIf { it.provider.id == config.providerId && it.isLlmCatalogConnected }
                ?: return AgentCreation.Rejected(Rejection.ProviderUnavailable)
            entry.chooseGemini(config.model, config.reasoningEffort) ?: return AgentCreation.Rejected(Rejection.InvalidConfiguration)
        }
        is AgentProviderSelection.Responses -> {
            val entry = catalog?.takeIf { (config.providerId == null || it.provider.id == config.providerId) && it.isLlmCatalogConnected }
                ?: return AgentCreation.Rejected(Rejection.ProviderUnavailable)
            if (entry.provider.protocol.responsesProtocol == null || config.model.value.isBlank()) {
                return AgentCreation.Rejected(Rejection.InvalidConfiguration)
            }
            entry.chooseResponses(
                model = config.model,
                reasoningEffort = config.reasoningEffort,
                serviceTier = config.serviceTier,
            )?.bind(entry.provider.id) ?: return AgentCreation.Rejected(Rejection.InvalidConfiguration)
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
    private val defaults: suspend () -> KodexNewSessionSettings = { KodexNewSessionSettings() },
    private val resolveCatalog: suspend (String?) -> ProviderCatalogEntry? = { null },
    private val resolveCatalogWithIdentity: (suspend (String?, Boolean) -> CreationCatalogHandle?)? = null,
    private val revalidateCatalog: (suspend (String, Any) -> ProviderCatalogEntry?)? = null,
    private val acpClientLookup: AcpClientConfigLookup? = null,
    private val environments: suspend () -> List<EnvironmentDescriptor> = { emptyList() },
    private val cwdValidator: CwdValidatorPort = CwdValidatorPort { _, query ->
        DirectoryValidationResult.Directory(query.path)
    },
) {
    internal suspend fun allocationRejection(decision: AgentCreation.Ready): Rejection? {
        val config = decision.settings.runner.providerConfig
        val providerId = when (config) {
            is AgentProviderConfig.Responses -> config.providerId
            is AgentProviderConfig.Gemini -> config.providerId
            is AgentProviderConfig.Acp -> return null
        }
        val entry = if (revalidateCatalog != null) {
            val identity = decision.catalogIdentity ?: return Rejection.ProviderUnavailable
            revalidateCatalog.invoke(providerId, identity)
        } else {
            resolveCatalog(providerId)
        }?.takeIf { it.provider.id == providerId && it.isLlmCatalogConnected }
            ?: return Rejection.ProviderUnavailable
        val valid = when (config) {
            is AgentProviderConfig.Gemini ->
                entry.chooseGemini(config.model, config.reasoningEffort) == config &&
                    (decision.rowSource == null || entry.exactCatalogRow(config.model)?.source == decision.rowSource)
            is AgentProviderConfig.Responses ->
                entry.chooseResponses(
                    model = config.model,
                    reasoningEffort = config.reasoningEffort,
                    serviceTier = config.serviceTier,
                )?.bind(entry.provider.id) == config &&
                    (decision.rowSource == null || entry.exactCatalogRow(config.model)?.source == decision.rowSource)
            is AgentProviderConfig.Acp -> true
        }
        return if (valid) null else Rejection.InvalidConfiguration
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
        val environmentId = cwd?.environmentId ?: source?.cwd?.environmentId ?: defaults.defaultEnvironmentId
            ?: return AgentCreation.Rejected(Rejection.EnvironmentRequired)
        val owner = currentUser()
        if (environments().none { it.environmentId.value == environmentId && it.owner?.isVisibleTo(owner) == true }) {
            return AgentCreation.Rejected(Rejection.UnknownEnvironment)
        }
        val config = selectProvider(source, defaults, provider)
        val acp = (config as? AgentProviderConfig.Acp)?.let { acpClientLookup?.getClientConfig(it.clientConfigId) }
        val catalogHandle: CreationCatalogHandle?
        val catalog: ProviderCatalogEntry? = when (config) {
            is AgentProviderConfig.Acp -> {
                catalogHandle = null
                null
            }
            is AgentProviderConfig.Gemini -> {
                catalogHandle = resolveCatalogWithIdentity?.invoke(config.providerId, false)
                catalogHandle?.entry ?: if (resolveCatalogWithIdentity == null) resolveCatalog(config.providerId) else null
            }
            is AgentProviderSelection.Responses -> {
                if (config.providerId?.isBlank() == true) {
                    catalogHandle = null
                    null
                } else {
                    catalogHandle = resolveCatalogWithIdentity?.invoke(config.providerId, config.providerId == null)
                    catalogHandle?.entry ?: if (resolveCatalogWithIdentity == null) resolveCatalog(config.providerId) else null
                }
            }
        }
        val decision = resolveAgentCreation(
            source, defaults, cwd, provider, acp, catalog,
        )
        if (decision !is AgentCreation.Ready) return decision
        val resolvedRowSource = when (val bound = decision.settings.runner.providerConfig) {
            is AgentProviderConfig.Responses -> catalog?.exactCatalogRow(bound.model)?.source
            is AgentProviderConfig.Gemini -> catalog?.exactCatalogRow(bound.model)?.source
            is AgentProviderConfig.Acp -> null
        }
        val target = decision.settings.cwd
        return when (val result = cwdValidator.validate(target.environmentId, decision.directory)) {
            is DirectoryValidationResult.Directory -> decision.copy(
                settings = decision.settings.copy(cwd = target.copy(path = result.path)),
            ).withCatalogProvenance(
                catalogIdentity = catalogHandle?.catalogIdentity,
                rowSource = resolvedRowSource,
            )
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
