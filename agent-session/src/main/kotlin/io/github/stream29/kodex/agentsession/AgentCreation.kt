package io.github.stream29.kodex.agentsession

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.FixedLegacyResponses
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfig
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.app.settings.contract.LlmAdmission
import io.github.stream29.kodex.app.settings.contract.LlmBlockReason
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.admit
import io.github.stream29.kodex.app.settings.contract.admitLegacyResponses
import io.github.stream29.kodex.app.settings.contract.exactCatalogRow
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

private sealed interface CreationSelection {
    data class Current(val config: LlmConfig) : CreationSelection
    data class LegacySource(val legacy: FixedLegacyResponses) : CreationSelection
    data class Rejected(val reason: Rejection) : CreationSelection
}

/** Resolves creation from captured facts; host I/O only canonicalizes the resulting directory. */
public fun resolveAgentCreation(
    source: KodexAgentSettings?,
    defaults: CreationDefaults,
    requestedCwd: AgentCwd?,
    requestedProvider: LlmConfig?,
    acpConfig: AcpClientConfig?,
    catalog: ProviderCatalogEntry? = null,
): AgentCreation = resolveSelectedCreation(
    source, defaults.defaultWorkspace, requestedCwd,
    selectCreationConfig(source, defaults, requestedProvider), acpConfig, catalog,
)

private fun resolveSelectedCreation(
    source: KodexAgentSettings?,
    defaultWorkspace: CreationDefaultWorkspace,
    requestedCwd: AgentCwd?,
    input: CreationSelection,
    acpConfig: AcpClientConfig?,
    catalog: ProviderCatalogEntry?,
): AgentCreation {
    val base = source?.cwd ?: (defaultWorkspace as? CreationDefaultWorkspace.Available)?.cwd
    val cwd = requestedCwd ?: base ?: return AgentCreation.Rejected(
        if (source == null && defaultWorkspace == CreationDefaultWorkspace.Unavailable) {
            Rejection.UnknownEnvironment
        } else {
            Rejection.EnvironmentRequired
        },
    )
    val sameEnvironment = cwd.environmentId == base?.environmentId
    if (!sameEnvironment && !isAbsoluteOrHome(cwd.path)) return AgentCreation.Rejected(Rejection.InvalidDirectory)
    val basePath = base?.path
    val relativeToBase = sameEnvironment && basePath != null && !isAbsoluteOrHome(cwd.path)
    val baseIsHome = basePath != null && (basePath == "~" || basePath.startsWith("~/") || basePath.startsWith("~\\"))
    if (relativeToBase && baseIsHome && isWindowsSpecialRelativePath(cwd.path)) {
        return AgentCreation.Rejected(Rejection.InvalidDirectory)
    }

    var acpFrozenDefaultModel: String? = null
    val provider: LlmConfig = when (input) {
        is CreationSelection.Rejected -> return AgentCreation.Rejected(input.reason)
        is CreationSelection.LegacySource -> {
            val legacy = input.legacy
            val entry = catalog ?: return AgentCreation.Rejected(Rejection.ProviderUnavailable)
            when (val admission = entry.admitLegacyResponses(legacy)) {
                is LlmAdmission.Ready -> admission.config
                is LlmAdmission.Blocked -> return AgentCreation.Rejected(admission.reason.toCreationRejection())
                LlmAdmission.Pending,
                LlmAdmission.Unknown,
                -> return AgentCreation.Rejected(Rejection.InvalidConfiguration)
            }
        }
        is CreationSelection.Current -> when (val config = input.config) {
            is LlmConfig.Acp -> {
                val valid = resolveAcpClientBinding(config.clientConfigId, cwd.environmentId, acpConfig) as? AcpClientBinding.Valid
                    ?: return AgentCreation.Rejected(Rejection.InvalidConfiguration)
                val sourceAcp = (source?.runner as? AgentRunnerSettings.Acp)
                    ?.takeIf { it.providerConfig.value.clientConfigId == config.clientConfigId }
                acpFrozenDefaultModel = when {
                    "model" in config.overrides -> null
                    sourceAcp != null && "model" !in sourceAcp.providerConfig.value.overrides -> sourceAcp.frozenDefaultModel
                    else -> valid.config.defaults["model"]
                }
                config
            }
            is LlmConfig.Structured -> {
                val entry = catalog ?: return AgentCreation.Rejected(Rejection.ProviderUnavailable)
                when (val admission = entry.admit(config)) {
                    is LlmAdmission.Ready -> admission.config
                    is LlmAdmission.Blocked -> return AgentCreation.Rejected(admission.reason.toCreationRejection())
                    LlmAdmission.Pending,
                    LlmAdmission.Unknown,
                    -> return AgentCreation.Rejected(Rejection.InvalidConfiguration)
                }
            }
        }
    }
    val directoryPath = if (relativeToBase && baseIsHome) {
        when {
            cwd.path == "." -> basePath
            basePath == "~" -> "~/${cwd.path}"
            else -> "${basePath.trimEnd('/', '\\')}${basePath[1]}${cwd.path}"
        }
    } else {
        cwd.path
    }
    val launchBaseDirectory = if (sameEnvironment && basePath != null && !baseIsHome) basePath else ""
    val runner = when (provider) {
        is LlmConfig.Acp -> AgentRunnerSettings.Acp(Recorded.Current(provider), frozenDefaultModel = acpFrozenDefaultModel)
        else -> AgentRunnerSettings.fresh(provider)
    }
    return AgentCreation.Ready(
        KodexAgentSettings(
            cwd = cwd,
            runner = runner,
        ),
        DirectoryQuery(
            directoryPath,
            launchBaseDirectory,
        ),
    )
}

private fun selectCreationConfig(
    source: KodexAgentSettings?,
    defaults: CreationDefaults,
    requested: LlmConfig?,
): CreationSelection {
    if (requested != null) return CreationSelection.Current(requested)
    source?.runner?.providerConfig?.let { recorded ->
        return when (recorded) {
            is Recorded.Current -> CreationSelection.Current(recorded.value)
            is Recorded.Legacy -> CreationSelection.LegacySource(recorded.value)
        }
    }
    return when (val default = defaults.defaultRunner) {
        is CreationDefaultRunner.Available -> CreationSelection.Current(default.config)
        is CreationDefaultRunner.Unavailable -> CreationSelection.Rejected(default.reason)
        CreationDefaultRunner.Unset -> CreationSelection.Rejected(Rejection.InvalidConfiguration)
    }
}

public fun isAbsoluteOrHome(path: String): Boolean =
    path.startsWith('/') || path.startsWith("\\\\") ||
        path == "~" || path.startsWith("~/") || path.startsWith("~\\") ||
        (path.length >= 3 && path[0].isLetter() && path[1] == ':' && path[2] in "/\\")

private fun isWindowsSpecialRelativePath(path: String): Boolean =
    path.startsWith('\\') || (path.length >= 2 && path[0].isLetter() && path[1] == ':')

/** Shared I/O adapter for roots and children; no allocation happens before the directory is validated. */
public class AgentCreationResolver private constructor(
    private val cwdValidator: CwdValidatorPort,
    private val loadDefaults: suspend () -> CreationDefaults,
    private val resolveCatalog: suspend (String) -> ProviderCatalogEntry?,
    private val resolveCatalogWithIdentity: (suspend (String) -> CreationCatalogHandle?)?,
    private val revalidateCatalog: (suspend (String, Any) -> ProviderCatalogEntry?)?,
    private val acpClientLookup: AcpClientConfigLookup?,
    private val environments: suspend () -> List<EnvironmentDescriptor>,
) {
    public constructor() : this(defaults = { CreationDefaults(CreationDefaultWorkspace.Unset, CreationDefaultRunner.Unset) })

    public constructor(
        defaults: suspend () -> CreationDefaults = { CreationDefaults(CreationDefaultWorkspace.Unset, CreationDefaultRunner.Unset) },
        resolveCatalog: suspend (String) -> ProviderCatalogEntry? = { null },
        resolveCatalogWithIdentity: (suspend (String) -> CreationCatalogHandle?)? = null,
        revalidateCatalog: (suspend (String, Any) -> ProviderCatalogEntry?)? = null,
        acpClientLookup: AcpClientConfigLookup? = null,
        environments: suspend () -> List<EnvironmentDescriptor> = { emptyList() },
        cwdValidator: CwdValidatorPort = CwdValidatorPort { _, query -> DirectoryValidationResult.Directory(query.path) },
    ) : this(
        cwdValidator, defaults, resolveCatalog, resolveCatalogWithIdentity,
        revalidateCatalog, acpClientLookup, environments,
    )

    public companion object {
        public fun withCreationDefaults(
            defaults: suspend () -> CreationDefaults,
            resolveCatalogWithIdentity: suspend (String) -> CreationCatalogHandle?,
            revalidateCatalog: suspend (String, Any) -> ProviderCatalogEntry?,
            acpClientLookup: AcpClientConfigLookup,
            environments: suspend () -> List<EnvironmentDescriptor>,
            cwdValidator: CwdValidatorPort,
        ): AgentCreationResolver = AgentCreationResolver(
            cwdValidator, defaults, { null }, resolveCatalogWithIdentity, revalidateCatalog, acpClientLookup, environments,
        )
    }

    internal suspend fun allocationRejection(decision: AgentCreation.Ready): Rejection? {
        val config = when (val recorded = decision.settings.runner.providerConfig) {
            is Recorded.Current -> recorded.value
            is Recorded.Legacy -> return Rejection.InvalidConfiguration
        }
        val providerId = when (config) {
            is LlmConfig.Structured -> config.providerId
            is LlmConfig.Acp -> return null
        }
        val entry = if (revalidateCatalog != null) {
            val identity = decision.catalogIdentity ?: return Rejection.ProviderUnavailable
            revalidateCatalog.invoke(providerId, identity)
        } else {
            resolveCatalog(providerId)
        } ?: return Rejection.ProviderUnavailable
        return when (val admission = entry.admit(config)) {
            is LlmAdmission.Ready ->
                if (decision.rowSource == null || admission.row.source == decision.rowSource) null
                else Rejection.InvalidConfiguration
            is LlmAdmission.Blocked -> admission.reason.toCreationRejection()
            LlmAdmission.Pending,
            LlmAdmission.Unknown,
            -> Rejection.InvalidConfiguration
        }
    }

    public suspend fun resolve(
        source: KodexAgentSettings?,
        cwd: AgentCwd?,
        provider: LlmConfig?,
        conditions: CreationConditions? = null,
        isRoot: Boolean = false,
    ): AgentCreation {
        val defaults = loadDefaults()
        val external = conditions?.externalRootCheck
        if (external != null) {
            if (!isRoot || source != null) return AgentCreation.Rejected(Rejection.InvalidSource)
        } else if (conditions != null) {
            if (source == null) return AgentCreation.Rejected(Rejection.InvalidSource)
            conditions.mismatch(source.creationFacts(), defaults.defaultRunner)?.let {
                return AgentCreation.Rejected(if (isRoot) Rejection.InvalidSource else it)
            }
        }
        val environmentId = when {
            cwd != null -> cwd.environmentId
            source != null -> source.cwd.environmentId
            else -> when (val workspace = defaults.defaultWorkspace) {
                is CreationDefaultWorkspace.Available -> workspace.cwd.environmentId
                CreationDefaultWorkspace.Unavailable -> return AgentCreation.Rejected(Rejection.UnknownEnvironment)
                CreationDefaultWorkspace.Unset -> return AgentCreation.Rejected(Rejection.EnvironmentRequired)
            }
        }
        val owner = currentUser()
        val inventory = environments()
        fun visible(environment: EnvironmentDescriptor): Boolean = environment.owner?.isVisibleTo(owner) == true
        if (inventory.none { it.environmentId.value == environmentId && visible(it) }) {
            return AgentCreation.Rejected(Rejection.UnknownEnvironment)
        }
        external?.invoke(defaults, inventory.filter(::visible))?.let { return AgentCreation.Rejected(it) }
        val input = selectCreationConfig(source, defaults, provider)
        val acpSelection = (input as? CreationSelection.Current)?.config as? LlmConfig.Acp
        val acp = acpSelection?.let { acpClientLookup?.getClientConfig(it.clientConfigId) }
        val providerId = when (input) {
            is CreationSelection.Current -> (input.config as? LlmConfig.Structured)?.providerId
            is CreationSelection.LegacySource -> input.legacy.providerId
            is CreationSelection.Rejected -> null
        }
        val catalogHandle = providerId?.let { resolveCatalogWithIdentity?.invoke(it) }
        val catalog = if (providerId != null && resolveCatalogWithIdentity == null) resolveCatalog(providerId) else catalogHandle?.entry
        val decision = resolveSelectedCreation(
            source, defaults.defaultWorkspace, cwd, input, acp, catalog,
        )
        if (decision !is AgentCreation.Ready) return decision
        val resolvedRowSource = when (val bound = decision.settings.runner.providerConfig) {
            is Recorded.Current -> when (val cfg = bound.value) {
                is LlmConfig.Structured -> catalog?.exactCatalogRow(cfg.model)?.source
                is LlmConfig.Acp -> null
            }
            is Recorded.Legacy -> null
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

private fun LlmBlockReason.toCreationRejection(): Rejection = when (this) {
    LlmBlockReason.ProviderUnavailable,
    LlmBlockReason.LlmDisabled,
    LlmBlockReason.CatalogDisconnected,
    -> Rejection.ProviderUnavailable
    LlmBlockReason.ProtocolMismatch,
    LlmBlockReason.LegacyFieldUnset,
    LlmBlockReason.ModelMissing,
    LlmBlockReason.RowIneligible,
    LlmBlockReason.ParameterUnsupported,
    -> Rejection.InvalidConfiguration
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
    public val provider: RecordedLlmConfig,
)

/** Only dependencies of the caller's preselection, checked against the first service read. */
public class CreationConditions private constructor(
    private val matchesSelection: ((RecordedLlmConfig, CreationDefaultRunner) -> Boolean)?,
    private val borrowedEnvironmentId: String?,
    private val borrowedCwd: AgentCwd?,
    internal val externalRootCheck: ((CreationDefaults, List<EnvironmentDescriptor>) -> Rejection?)?,
) {
    public constructor(
        borrowedEnvironmentId: String?,
        borrowedCwd: AgentCwd? = null,
    ) : this(null, borrowedEnvironmentId, borrowedCwd, null)

    public companion object {
        public fun forSource(
            borrowedEnvironmentId: String?,
            matchesSelection: (RecordedLlmConfig, CreationDefaultRunner) -> Boolean,
        ): CreationConditions = CreationConditions(matchesSelection, borrowedEnvironmentId, null, null)

        public fun forExternalRoot(
            check: (CreationDefaults, List<EnvironmentDescriptor>) -> Rejection?,
        ): CreationConditions = CreationConditions(null, null, null, check)
    }

    internal fun mismatch(source: CreationFacts, defaultRunner: CreationDefaultRunner): Rejection? = when {
        borrowedCwd != null && borrowedCwd != source.cwd -> Rejection.InvalidDirectory
        borrowedEnvironmentId != null && borrowedEnvironmentId != source.cwd.environmentId -> Rejection.InvalidDirectory
        matchesSelection?.invoke(source.provider, defaultRunner) == false -> Rejection.InvalidConfiguration
        else -> null
    }
}

internal fun KodexAgentSettings.creationFacts(): CreationFacts =
    CreationFacts(cwd, runner.providerConfig)
