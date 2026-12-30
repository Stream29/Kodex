package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerLifecycle
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerOwnerId
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.hasOnlineAcpClient
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.DraftLocationOverride
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.DraftProviderConflict
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.DraftProviderOverride
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.DraftProviderSelection
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionDraftSettings
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionLocalOverrides
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.LlmAdmission
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.admit
import io.github.stream29.kodex.frontend.component.composer.viewmodel.agent.createComposerDraft
import io.github.stream29.kodex.frontend.component.application.viewmodel.newsession.NewSessionDraftFrame
import io.github.stream29.kodex.frontend.component.application.viewmodel.newsession.NewSessionDraftPort
import io.github.stream29.kodex.frontend.component.application.viewmodel.newsession.PendingFirstSubmit
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.LegacyRunnerRef
import io.github.stream29.kodex.rpc.models.RecordedRunnerSetting
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.rpc.models.admit
import io.github.stream29.kodex.rpc.models.effective
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlin.uuid.Uuid

private data class SharedDraftSelection(
    val userRevision: Long,
    val tenantRevision: Long,
    val defaultWorkspace: SettingChoice<AgentCwd>,
    val defaultRunner: SettingChoice<RecordedRunnerSetting>,
)

private fun SharedSettingsSnapshot.draftSelection(): SharedDraftSelection {
    val effective = this.effective
    return SharedDraftSelection(
        userRevision = userRevision,
        tenantRevision = tenantRevision,
        defaultWorkspace = effective.defaultWorkspace,
        defaultRunner = effective.defaultRunner,
    )
}

private data class DefaultLocationTarget(
    val environmentId: String,
    val path: String,
    val followedWorkspace: AgentCwd?,
)

private data class HomeResolutionTarget(
    val environmentId: String,
    val revision: Long,
)

private sealed interface FirstSubmitSlot {
    val cwd: AgentCwd
    val locationRevision: Long
    val provider: LlmConfig
    val capturedSelection: SharedDraftSelection
    val followWorkspace: Boolean
    val followProvider: Boolean
    val legacyReference: LegacyRunnerRef?

    data class Creating(
        override val cwd: AgentCwd,
        override val locationRevision: Long,
        override val provider: LlmConfig,
        override val capturedSelection: SharedDraftSelection,
        override val followWorkspace: Boolean,
        override val followProvider: Boolean,
        override val legacyReference: LegacyRunnerRef? = null,
    ) : FirstSubmitSlot

    data class PendingRoot(
        override val cwd: AgentCwd,
        override val locationRevision: Long,
        override val provider: LlmConfig,
        override val capturedSelection: SharedDraftSelection,
        override val followWorkspace: Boolean,
        override val followProvider: Boolean,
        override val legacyReference: LegacyRunnerRef? = null,
        val rootAgentId: AgentId,
        val initialRevertClock: RevertClock,
        val commandId: String,
        val draftRevision: Long,
    ) : FirstSubmitSlot
}

private data class VerifiedPendingRoot<L>(
    val location: L,
    val selection: SharedDraftSelection,
    val catalogs: List<ProviderCatalogEntry>,
    val acpClients: List<AcpClientConfig>?,
    val environments: List<EnvironmentDescriptor>,
)

internal class RpcSessionDraft constructor(
    private val initialWorkingDirectory: String,
    private val views: RpcSessionViews,
    private val global: RpcGlobalSettings,
    ownerScope: CoroutineScope,
    initialEnvironmentId: String,
) : NewSessionDraftPort {
    private val backend = views.draftBackend
    private val reportFailure = views::reportDraftFailure
    private val preferredEnvironmentId = initialEnvironmentId.trim()
    private val acpClients: StateFlow<List<AcpClientConfig>?> = global.acpClientsOrNull
    private val sharedSelection: StateFlow<SharedDraftSelection> =
        global.sharedSnapshots.projectState { it.draftSelection() }
    private val seedLocation = resolveDefaultLocation(
        global.sharedSnapshots.value.draftSelection(),
        global.environments.value.onlineIds(),
    )
    private val submission = Mutex()
    private var userInteracted: Boolean = false
    private val homeRetry = MutableStateFlow(0L)

    private data class DraftLocation(
        val environmentId: String,
        val path: String,
        val revision: Long,
        val locationOverride: DraftLocationOverride? = null,
        val locationEditedBlankPath: Boolean = false,
        val providerOverride: DraftProviderOverride? = null,
        val localOverrideModified: Boolean = false,
        val followedWorkspace: AgentCwd? = null,
        val pathFromHomeExpansion: Boolean = false,
    ) {
        val cwd: AgentCwd? get() = environmentId.takeIf { it.isNotBlank() && '\u0000' !in it }?.let { id ->
            path.takeIf { it.isNotBlank() && '\u0000' !in it }?.let { AgentCwd(id, it) }
        }

        val isLocationOverridden: Boolean
            get() = locationOverride != null || locationEditedBlankPath

        fun homeTarget(): HomeResolutionTarget? =
            if (path == "~" && environmentId.isNotBlank() && '\u0000' !in environmentId) {
                HomeResolutionTarget(environmentId, revision)
            } else null

        fun toLocalOverrides(): NewSessionLocalOverrides = NewSessionLocalOverrides(
            locationOverride = locationOverride,
            providerOverride = providerOverride,
        )
    }

    private data class DraftState(
        val location: DraftLocation,
        val firstSubmit: FirstSubmitSlot? = null,
        val closed: Boolean = false,
    )

    private val state = MutableStateFlow(
        DraftState(
            DraftLocation(
                environmentId = seedLocation.environmentId,
                path = seedLocation.path,
                revision = 0,
                followedWorkspace = seedLocation.followedWorkspace,
            ),
        ),
    )
    private val location: StateFlow<DraftLocation> = state.projectState { it.location }
    private val owner = SupervisorJob(requireNotNull(ownerScope.coroutineContext[Job]) {
        "A draft requires an explicit coroutine owner."
    })
    private val composerScope = CoroutineScope(ownerScope.coroutineContext + owner)
    override val localOverrides: StateFlow<NewSessionLocalOverrides?> =
        location.projectState { loc -> if (!loc.localOverrideModified) null else loc.toLocalOverrides() }
    override val frame: StateFlow<NewSessionDraftFrame> = combine(
        state,
        sharedSelection,
        global.providerCatalogs,
        acpClients,
        global.environments,
        ::projectFrame,
    ).stateIn(
        composerScope,
        SharingStarted.Eagerly,
        projectFrame(
            state.value,
            sharedSelection.value,
            global.providerCatalogs.value,
            acpClients.value,
            global.environments.value,
        ),
    )
    override val settings: StateFlow<NewSessionDraftSettings> = frame.projectState { it.settings }
    override val providerCatalog: StateFlow<List<ProviderCatalogEntry>> = frame.projectState { it.providerCatalog }
    override val environmentId: StateFlow<String> = frame.projectState { it.environmentId }
    override val environments: StateFlow<List<EnvironmentDescriptor>> = frame.projectState { it.environments }

    private fun project(
        selection: SharedDraftSelection,
        catalogs: List<ProviderCatalogEntry>,
        clients: List<AcpClientConfig>?,
        loc: DraftLocation,
    ): NewSessionDraftSettings =
        NewSessionDraftSettings(
            cwd = loc.cwd,
            providerSelection = providerFor(selection, catalogs, clients, loc),
        )

    private fun projectFrame(
        current: DraftState,
        selection: SharedDraftSelection,
        catalogs: List<ProviderCatalogEntry>,
        clients: List<AcpClientConfig>?,
        envs: List<EnvironmentDescriptor>,
    ): NewSessionDraftFrame {
        val loc = current.location
        val projectedSettings = project(selection, catalogs, clients, loc)
        val pending = if (!current.closed) {
            (current.firstSubmit as? FirstSubmitSlot.PendingRoot)
                ?.takeIf { it.matchesIdentity(loc, selection, clients, envs.onlineIds()) }
                ?.let { slot ->
                    PendingFirstSubmit(
                        rootAgentId = slot.rootAgentId,
                        cwd = slot.cwd,
                        capturedProvider = slot.provider,
                        followProvider = slot.followProvider,
                        legacyReference = slot.legacyReference,
                    )
                }
        } else null
        return NewSessionDraftFrame(
            settings = projectedSettings,
            environmentId = loc.environmentId,
            environments = envs,
            providerCatalog = catalogs,
            acpClients = clients,
            pendingFirstSubmit = pending,
        )
    }

    override val composer: ComposerViewModel = createComposerDraft(ComposerOwnerId("session-draft"), composerScope)

    init {
        owner.invokeOnCompletion { close() }
        composerScope.launch {
            combine(
                sharedSelection,
                state,
                environments.projectState { it.onlineIds() },
                global.providerCatalogs,
                acpClients,
            ) { _, _, _, _, _ -> Unit }.collect {
                reconcileState()
            }
        }
        composerScope.launch {
            combine(
                location.projectState { it.homeTarget() },
                environments.projectState { it.onlineIds() },
                homeRetry,
            ) { target, online, retry ->
                target?.takeIf { it.environmentId in online }?.let { it to retry }
            }.distinctUntilChanged().collectLatest { request ->
                if (request != null) resolveHome(request.first)
            }
        }
    }

    private fun currentSharedSelection(): SharedDraftSelection =
        global.sharedSnapshots.value.draftSelection()

    private fun reconcileState() {
        state.update { current ->
            if (current.closed) return@update current
            val selection = currentSharedSelection()
            val clients = global.acpClientsOrNull.value
            val online = global.environments.value.onlineIds()
            val activeSlot = current.firstSubmit?.takeIf {
                it.matchesIdentity(current.location, selection, clients, online)
            }
            if (activeSlot != null) return@update current
            val loc = current.location
            val reconciledLocation = if (loc.isLocationOverridden) {
                loc
            } else {
                val target = resolveDefaultLocation(selection, online)
                if (target.environmentId == loc.environmentId && target.followedWorkspace == loc.followedWorkspace) {
                    loc
                } else {
                    loc.next(target.environmentId, target.path).copy(
                        followedWorkspace = target.followedWorkspace,
                        pathFromHomeExpansion = false,
                        providerOverride = if (loc.providerOverride != null) {
                            loc.providerAfterMove(target.environmentId)
                        } else null,
                    )
                }
            }
            if (reconciledLocation == loc && current.firstSubmit == null) {
                current
            } else {
                current.copy(location = reconciledLocation, firstSubmit = null)
            }
        }
    }

    private fun resolveDefaultLocation(
        selection: SharedDraftSelection,
        online: Set<String>,
    ): DefaultLocationTarget = when (val choice = selection.defaultWorkspace) {
        // Explicit configured workspace must not fall back to another environment when offline or missing.
        is SettingChoice.Set -> DefaultLocationTarget(
            environmentId = choice.value.environmentId,
            path = choice.value.path,
            followedWorkspace = choice.value,
        )
        SettingChoice.Default, SettingChoice.Unset -> {
            val envId = preferredEnvironmentId.takeIf { it in online }.orEmpty()
            DefaultLocationTarget(
                environmentId = envId,
                path = fallbackPath(envId),
                followedWorkspace = null,
            )
        }
    }

    private fun fallbackPath(environmentId: String): String = when {
        environmentId.isEmpty() -> ""
        initialWorkingDirectory.isNotBlank() &&
            (preferredEnvironmentId.isBlank() || environmentId == preferredEnvironmentId) -> initialWorkingDirectory
        else -> "~"
    }

    private fun resetPathForEnvironment(environmentId: String, selection: SharedDraftSelection): String = when {
        environmentId.isEmpty() -> ""
        selection.defaultWorkspace is SettingChoice.Set && selection.defaultWorkspace.value.environmentId == environmentId ->
            selection.defaultWorkspace.value.path
        initialWorkingDirectory.isNotBlank() &&
            (preferredEnvironmentId.isBlank() || environmentId == preferredEnvironmentId) &&
            selection.defaultWorkspace !is SettingChoice.Set ->
            initialWorkingDirectory
        else -> "~"
    }

    private fun resolveSharedDefault(
        selection: SharedDraftSelection,
        catalogs: List<ProviderCatalogEntry>,
        clients: List<AcpClientConfig>?,
        environmentId: String,
    ): DraftProviderSelection = when (val choice = selection.defaultRunner) {
        SettingChoice.Default, SettingChoice.Unset -> DraftProviderSelection.Unselected
        is SettingChoice.Set -> when (val recorded = choice.value) {
            is Recorded.Current -> when (val config = recorded.value) {
                is LlmConfig.Acp -> resolveSharedAcpDefault(config, clients, environmentId)
                is LlmConfig.Structured -> DraftProviderSelection.Following(config)
            }
            is Recorded.Legacy -> {
                val legacy = recorded.value
                DraftProviderSelection.FollowingLegacy(
                    reference = legacy,
                    admission = legacy.admit(catalogs),
                )
            }
        }
    }

    private fun resolveSharedAcpDefault(
        config: LlmConfig.Acp,
        clients: List<AcpClientConfig>?,
        environmentId: String,
    ): DraftProviderSelection {
        // ACP catalog not yet loaded: do not judge the default invalid prematurely.
        val catalog = clients ?: return DraftProviderSelection.Following(config)
        val client = catalog.firstOrNull { it.id == config.clientConfigId }
            ?: return DraftProviderSelection.Unavailable(
                ExecutionUnavailableReason.AcpClientUnavailable(config.clientConfigId),
            )
        if (environmentId.isNotEmpty() && client.environmentId != environmentId) {
            return DraftProviderSelection.Unavailable(
                reason = ExecutionUnavailableReason.AcpClientUnavailable(config.clientConfigId),
                conflict = DraftProviderConflict.AcpEnvironmentMismatch(
                    clientConfigId = config.clientConfigId,
                    clientName = client.name,
                    clientEnvironmentId = client.environmentId,
                    workspaceEnvironmentId = environmentId,
                ),
            )
        }
        return DraftProviderSelection.Following(config)
    }

    private fun providerFor(
        selection: SharedDraftSelection,
        catalogs: List<ProviderCatalogEntry>,
        clients: List<AcpClientConfig>?,
        location: DraftLocation,
    ): DraftProviderSelection = when (val override = location.providerOverride) {
        null -> resolveSharedDefault(selection, catalogs, clients, location.environmentId)
        is DraftProviderOverride.Selected -> DraftProviderSelection.Selected(override.configuration)
        DraftProviderOverride.PendingReselection -> DraftProviderSelection.Unavailable(null)
    }

    private fun DraftLocation.providerAfterMove(targetEnvironment: String): DraftProviderOverride? =
        if (targetEnvironment != environmentId &&
            providerOverride is DraftProviderOverride.Selected &&
            providerOverride.configuration is LlmConfig.Acp
        ) {
            DraftProviderOverride.PendingReselection
        } else {
            providerOverride
        }

    private fun DraftLocation.next(environmentId: String, path: String): DraftLocation {
        check(revision < Long.MAX_VALUE) { "Working directory revisions exhausted." }
        return copy(environmentId = environmentId, path = path, revision = revision + 1)
    }

    private fun DraftLocation.withProvider(
        configuration: LlmConfig,
        selection: SharedDraftSelection,
        catalogs: List<ProviderCatalogEntry>,
        clients: List<AcpClientConfig>?,
    ): DraftLocation {
        val selected = DraftProviderOverride.Selected(configuration)
        val current = providerFor(selection, catalogs, clients, this)
        val target = if (current == DraftProviderSelection.Selected(configuration)) this else next(environmentId, path)
        // An explicit choice pins the current location, rather than following new global defaults.
        val pinnedLocation = target.locationOverride ?: target.cwd?.let {
            DraftLocationOverride.Environment(
                environmentId = it.environmentId,
                path = if (target.pathFromHomeExpansion) null else it.path,
            )
        }
        return target.copy(
            providerOverride = selected,
            locationOverride = pinnedLocation,
            localOverrideModified = true,
            followedWorkspace = if (pinnedLocation != null) null else target.followedWorkspace,
        )
    }

    private fun FirstSubmitSlot.matchesIdentity(
        current: DraftLocation,
        selection: SharedDraftSelection,
        clients: List<AcpClientConfig>?,
        online: Set<String>,
    ): Boolean {
        if (current.environmentId != cwd.environmentId) return false
        if (current.path != cwd.path &&
            !(cwd.path == "~" && current.revision == locationRevision && current.path.isNotBlank())
        ) {
            return false
        }
        if ((followWorkspace || followProvider) && (
            selection.userRevision != capturedSelection.userRevision ||
                selection.tenantRevision != capturedSelection.tenantRevision
            )
        ) {
            return false
        }
        if (followWorkspace) {
            if (current.isLocationOverridden) return false
            if (selection.defaultWorkspace != capturedSelection.defaultWorkspace) return false
            val target = resolveDefaultLocation(selection, online)
            if (target.environmentId != current.environmentId) return false
            if (target.path != current.path &&
                !(target.path == "~" && current.pathFromHomeExpansion && current.path.isNotBlank())
            ) {
                return false
            }
        }
        val expectedProvider = provider
        if (expectedProvider is LlmConfig.Acp && clients != null) {
            val client = clients.firstOrNull { it.id == expectedProvider.clientConfigId } ?: return false
            if (client.environmentId != current.environmentId) return false
        }
        return if (followProvider) {
            current.providerOverride == null &&
                selection.defaultRunner == capturedSelection.defaultRunner
        } else {
            current.providerOverride == DraftProviderOverride.Selected(expectedProvider)
        }
    }

    private fun FirstSubmitSlot.matchesSelection(selection: DraftProviderSelection): Boolean = when (selection) {
        is DraftProviderSelection.Following ->
            followProvider && legacyReference == null && selection.configuration == provider
        is DraftProviderSelection.FollowingLegacy ->
            followProvider && legacyReference == selection.reference && selection.configuration == provider
        is DraftProviderSelection.Selected ->
            !followProvider && legacyReference == null && selection.configuration == provider
        DraftProviderSelection.Unselected, is DraftProviderSelection.Unavailable -> false
    }

    private fun FirstSubmitSlot.legacyReferenceResolvesToCaptured(catalogs: List<ProviderCatalogEntry>): Boolean {
        val ref = legacyReference ?: return true
        return (ref.admit(catalogs) as? LlmAdmission.Ready)?.config == provider
    }

    private fun DraftState.withUpdatedLocation(
        nextLocation: DraftLocation,
        selection: SharedDraftSelection,
        clients: List<AcpClientConfig>?,
        online: Set<String>,
        allowHomeExpansion: Boolean = false,
    ): DraftState {
        val keptSlot = firstSubmit?.takeIf { slot ->
            val sameLocation = nextLocation.environmentId == location.environmentId && (
                nextLocation.path == location.path ||
                    (allowHomeExpansion && location.path == "~")
                )
            sameLocation &&
                slot.matchesIdentity(location, selection, clients, online) &&
                slot.matchesIdentity(nextLocation, selection, clients, online)
        }
        return copy(location = nextLocation, firstSubmit = keptSlot)
    }

    private fun clearSlot(expected: FirstSubmitSlot) {
        state.update { current ->
            if (current.firstSubmit === expected) current.copy(firstSubmit = null) else current
        }
    }

    override fun restoreLocalOverrides(overrides: NewSessionLocalOverrides, onlyIfUntouched: Boolean) {
        if (state.value.closed || !owner.isActive) return
        if (onlyIfUntouched && userInteracted) return
        if (overrides.isEmpty) return
        state.update { current ->
            if (current.closed || (onlyIfUntouched && userInteracted)) return@update current
            val loc = current.location
            val nextLoc = when (val locOverride = overrides.locationOverride) {
                null -> loc
                is DraftLocationOverride.PathOnly -> loc.next(
                    locOverride.cwd.environmentId,
                    locOverride.cwd.path,
                ).copy(
                    locationOverride = locOverride,
                    locationEditedBlankPath = false,
                    followedWorkspace = null,
                    pathFromHomeExpansion = false,
                )
                is DraftLocationOverride.Environment -> loc.next(
                    locOverride.environmentId,
                    locOverride.path ?: "~",
                ).copy(
                    locationOverride = locOverride,
                    locationEditedBlankPath = false,
                    followedWorkspace = null,
                    pathFromHomeExpansion = false,
                )
            }
            val nextProvider = if (overrides.providerOverride != null) {
                overrides.providerOverride
            } else if (nextLoc.environmentId != loc.environmentId) {
                loc.providerAfterMove(nextLoc.environmentId)
            } else {
                loc.providerOverride
            }
            current.withUpdatedLocation(
                nextLoc.copy(providerOverride = nextProvider),
                currentSharedSelection(),
                global.acpClientsOrNull.value,
                global.environments.value.onlineIds(),
            )
        }
    }

    private fun checkOpen() {
        check(!state.value.closed) { "The draft is closed." }
        owner.ensureActive()
    }

    override fun selectProvider(expectedCwd: AgentCwd?, configuration: LlmConfig) {
        checkOpen()
        userInteracted = true
        state.update { current ->
            check(!current.closed) { "The draft is closed." }
            check(current.location.cwd == expectedCwd) { "The workspace changed. Select a provider again." }
            val selection = currentSharedSelection()
            val catalogs = global.providerCatalogs.value
            val clients = global.acpClientsOrNull.value
            val nextLocation = current.location.withProvider(configuration, selection, catalogs, clients)
            current.withUpdatedLocation(nextLocation, selection, clients, global.environments.value.onlineIds())
        }
    }

    override fun updateWorkingDirectory(path: String) {
        checkOpen()
        userInteracted = true
        state.update { current ->
            check(!current.closed) { "The draft is closed." }
            val loc = current.location
            val validEnv = loc.environmentId.isNotBlank() && '\u0000' !in loc.environmentId
            val validPath = path.isNotBlank() && '\u0000' !in path
            val nextLocation = if (validEnv && validPath) {
                val nextOverride = if (loc.locationOverride is DraftLocationOverride.Environment) {
                    DraftLocationOverride.Environment(loc.environmentId, path)
                } else {
                    DraftLocationOverride.PathOnly(AgentCwd(loc.environmentId, path))
                }
                loc.next(loc.environmentId, path).copy(
                    locationOverride = nextOverride,
                    locationEditedBlankPath = false,
                    localOverrideModified = true,
                    followedWorkspace = null,
                    pathFromHomeExpansion = false,
                )
            } else {
                loc.next(loc.environmentId, path).copy(
                    locationOverride = null,
                    locationEditedBlankPath = true,
                    localOverrideModified = loc.localOverrideModified || loc.locationOverride != null,
                    followedWorkspace = null,
                    pathFromHomeExpansion = false,
                )
            }
            current.withUpdatedLocation(
                nextLocation,
                currentSharedSelection(),
                global.acpClientsOrNull.value,
                global.environments.value.onlineIds(),
            )
        }
    }

    override fun updateEnvironmentAndDirectory(environmentId: String, path: String) {
        checkOpen()
        val normalized = environmentId.trim()
        if (normalized.isEmpty() || '\u0000' in normalized) return
        userInteracted = true
        state.update { current ->
            check(!current.closed) { "The draft is closed." }
            val loc = current.location
            val selection = currentSharedSelection()
            val validPath = path.isNotBlank() && '\u0000' !in path
            val nextLocation = loc.next(normalized, path).copy(
                locationOverride = DraftLocationOverride.Environment(normalized, path.takeIf { validPath }),
                locationEditedBlankPath = !validPath,
                localOverrideModified = true,
                followedWorkspace = null,
                pathFromHomeExpansion = false,
                providerOverride = loc.providerAfterMove(normalized),
            )
            current.withUpdatedLocation(nextLocation, selection, global.acpClientsOrNull.value, global.environments.value.onlineIds())
        }
    }

    override suspend fun selectEnvironment(environmentId: String) {
        checkOpen()
        val normalized = environmentId.trim()
        if (normalized.isEmpty() || '\u0000' in normalized) return
        userInteracted = true
        var explicitRetry = false
        state.update { current ->
            check(!current.closed) { "The draft is closed." }
            val previous = current.location
            val selection = currentSharedSelection()
            val nextLocation = if (previous.environmentId == normalized) {
                explicitRetry = previous.path == "~"
                val nextOverride = when (val existing = previous.locationOverride) {
                    is DraftLocationOverride.Environment -> existing
                    is DraftLocationOverride.PathOnly -> DraftLocationOverride.Environment(normalized, existing.cwd.path)
                    null -> if (previous.pathFromHomeExpansion || previous.path == "~" || previous.path.isBlank() || '\u0000' in previous.path) {
                        DraftLocationOverride.Environment(normalized, path = null)
                    } else {
                        DraftLocationOverride.Environment(normalized, path = previous.path)
                    }
                }
                previous.copy(
                    locationOverride = nextOverride,
                    localOverrideModified = true,
                    followedWorkspace = null,
                )
            } else {
                explicitRetry = false
                previous.next(normalized, "~").copy(
                    locationOverride = DraftLocationOverride.Environment(normalized, path = null),
                    locationEditedBlankPath = false,
                    localOverrideModified = true,
                    followedWorkspace = null,
                    pathFromHomeExpansion = false,
                    providerOverride = previous.providerAfterMove(normalized),
                )
            }
            current.withUpdatedLocation(nextLocation, selection, global.acpClientsOrNull.value, global.environments.value.onlineIds())
        }
        if (explicitRetry) homeRetry.update { it + 1L }
    }

    private suspend fun resolveHome(expected: HomeResolutionTarget) {
        if (expected.environmentId !in environments.value.onlineIds()) return
        val validated = try {
            backend.validateEnvironmentDirectory(
                expected.environmentId, DirectoryQuery(path = "~", launchBaseDirectory = ""),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!state.value.closed && owner.isActive && state.value.location.homeTarget() == expected) {
                reportFailure(
                    IllegalStateException("Could not resolve '~' in environment ${expected.environmentId}: ${failure.frontendDiagnostic()}", failure),
                )
            }
            return
        }
        if (validated is DirectoryValidationResult.Failure &&
            !state.value.closed &&
            owner.isActive &&
            state.value.location.homeTarget() == expected
        ) {
            reportFailure(
                IllegalStateException("Could not resolve '~' in environment ${expected.environmentId}: ${validated.reason}"),
            )
        }
        if (validated is DirectoryValidationResult.Directory &&
            validated.path.isNotBlank() &&
            '\u0000' !in validated.path &&
            !state.value.closed &&
            owner.isActive
        ) {
            state.update { current ->
                // A successful home lookup is not a user edit; submission may already hold this revision.
                if (current.closed || current.location.homeTarget() != expected) current
                else current.withUpdatedLocation(
                    current.location.copy(path = validated.path, pathFromHomeExpansion = true),
                    currentSharedSelection(),
                    global.acpClientsOrNull.value,
                    global.environments.value.onlineIds(),
                    allowHomeExpansion = true,
                )
            }
        }
    }

    override fun detachFirstSubmit(rootAgentId: AgentId) {
        state.update { current ->
            val pending = current.firstSubmit as? FirstSubmitSlot.PendingRoot ?: return@update current
            if (pending.rootAgentId != rootAgentId) current else current.copy(firstSubmit = null)
        }
    }

    private fun verifyActivePendingRoot(intent: FirstSubmitSlot.PendingRoot): VerifiedPendingRoot<DraftLocation>? {
        checkOpen()
        val current = state.value
        if (current.closed || current.firstSubmit !== intent) return null
        val selection = currentSharedSelection()
        val catalogs = global.providerCatalogs.value
        val clients = global.acpClientsOrNull.value
        val environments = global.environments.value
        if (!intent.matchesIdentity(current.location, selection, clients, environments.onlineIds())) {
            clearSlot(intent)
            return null
        }
        val composerState = composer.state.value
        if (composerState.lifecycle != ComposerLifecycle.Open || composerState.revision != intent.draftRevision) {
            return null
        }
        return VerifiedPendingRoot(current.location, selection, catalogs, clients, environments)
    }

    private fun canAutoSendFirstSubmit(
        intent: FirstSubmitSlot.PendingRoot,
        currentLocation: DraftLocation,
        capturedLocationRevision: Long,
        selection: SharedDraftSelection,
        catalogs: List<ProviderCatalogEntry>,
        clients: List<AcpClientConfig>?,
        online: Set<String>,
    ): Boolean {
        if (currentLocation.revision != capturedLocationRevision) return false
        if (!intent.matchesIdentity(currentLocation, selection, clients, online)) return false
        if (intent.followProvider && intent.legacyReference != null) {
            return intent.legacyReferenceResolvesToCaptured(catalogs)
        }
        return true
    }

    private fun matchesBoundRunner(boundSettings: KodexAgentSettings, expected: LlmConfig): Boolean =
        when (val recorded = boundSettings.runner.providerConfig) {
            is Recorded.Current -> recorded.value == expected
            is Recorded.Legacy -> false
        }

    private fun isBoundRunnerValid(
        boundSettings: KodexAgentSettings,
        catalogs: List<ProviderCatalogEntry>,
        clients: List<AcpClientConfig>?,
        environments: List<EnvironmentDescriptor>,
    ): Boolean =
        when (val recorded = boundSettings.runner.providerConfig) {
            is Recorded.Legacy -> false
            is Recorded.Current -> when (val config = recorded.value) {
                is LlmConfig.Structured -> catalogs.admit(config) is LlmAdmission.Ready
                is LlmConfig.Acp -> clients.orEmpty().hasOnlineAcpClient(
                    environments,
                    boundSettings.cwd.environmentId,
                    config.clientConfigId,
                )
            }
        }

    override suspend fun <T> submit(
        expectedRevision: Long,
        canSubmit: (NewSessionDraftFrame) -> Boolean,
        open: suspend (AgentId) -> T,
    ): T? {
        checkOpen()
        // tryLock is admission, not a queue: a duplicate cannot wait and consume a later draft.
        if (!submission.tryLock()) return null
        try {
            currentCoroutineContext().ensureActive()
            checkOpen()
            val captured = composer.state.value
            if (captured.lifecycle != ComposerLifecycle.Open ||
                captured.revision != expectedRevision || captured.text.isBlank()
            ) return null
            var capturedSelection = currentSharedSelection()
            var capturedCatalogs = global.providerCatalogs.value
            var capturedClients = global.acpClientsOrNull.value
            var capturedEnvironments = global.environments.value
            var capturedState = state.value
            var previous: FirstSubmitSlot.PendingRoot? = null
            state.update { current ->
                if (current.closed) {
                    capturedState = current
                    previous = null
                    return@update current
                }
                val selection = currentSharedSelection()
                val catalogs = global.providerCatalogs.value
                val clients = global.acpClientsOrNull.value
                val environments = global.environments.value
                val matching = (current.firstSubmit as? FirstSubmitSlot.PendingRoot)
                    ?.takeIf { it.matchesIdentity(current.location, selection, clients, environments.onlineIds()) }
                capturedSelection = selection
                capturedCatalogs = catalogs
                capturedClients = clients
                capturedEnvironments = environments
                if (matching != null) {
                    capturedState = current
                    previous = matching
                    current
                } else if (current.firstSubmit != null) {
                    val cleared = current.copy(firstSubmit = null)
                    capturedState = cleared
                    previous = null
                    cleared
                } else {
                    capturedState = current
                    previous = null
                    current
                }
            }
            checkOpen()
            val capturedLocation = capturedState.location
            val intent: FirstSubmitSlot.PendingRoot
            val persisted: T
            val existing = previous
            if (existing == null) {
                if (!capturedLocation.isLocationOverridden) {
                    val target = resolveDefaultLocation(capturedSelection, capturedEnvironments.onlineIds())
                    if (target.environmentId != capturedLocation.environmentId) return null
                    if (target.path != capturedLocation.path &&
                        !(target.path == "~" && capturedLocation.pathFromHomeExpansion && capturedLocation.path.isNotBlank())
                    ) {
                        return null
                    }
                }
                val capturedFrame = projectFrame(
                    capturedState,
                    capturedSelection,
                    capturedCatalogs,
                    capturedClients,
                    capturedEnvironments,
                )
                if (!canSubmit(capturedFrame)) return null
                val cwd = capturedFrame.settings.cwd ?: return null
                val provider: LlmConfig
                val followProvider: Boolean
                val legacyRef: LegacyRunnerRef?
                when (val sel = capturedFrame.settings.providerSelection) {
                    is DraftProviderSelection.Following -> {
                        provider = sel.configuration
                        followProvider = true
                        legacyRef = null
                    }
                    is DraftProviderSelection.FollowingLegacy -> {
                        provider = sel.configuration ?: return null
                        followProvider = true
                        legacyRef = sel.reference
                    }
                    is DraftProviderSelection.Selected -> {
                        provider = sel.configuration
                        followProvider = false
                        legacyRef = null
                    }
                    DraftProviderSelection.Unselected, is DraftProviderSelection.Unavailable ->
                        return null
                }
                val creating = FirstSubmitSlot.Creating(
                    cwd = cwd,
                    locationRevision = capturedLocation.revision,
                    provider = provider,
                    capturedSelection = capturedSelection,
                    followWorkspace = !capturedLocation.isLocationOverridden,
                    followProvider = followProvider,
                    legacyReference = legacyRef,
                )
                val preCheckSelection = currentSharedSelection()
                val preCheckCatalogs = global.providerCatalogs.value
                val preCheckClients = global.acpClientsOrNull.value
                val preCheckEnvironments = global.environments.value
                if (!creating.matchesIdentity(capturedLocation, preCheckSelection, preCheckClients, preCheckEnvironments.onlineIds())) {
                    return null
                }
                val preCheckFrame = projectFrame(
                    capturedState,
                    preCheckSelection,
                    preCheckCatalogs,
                    preCheckClients,
                    preCheckEnvironments,
                )
                if (!canSubmit(preCheckFrame) || !creating.matchesSelection(preCheckFrame.settings.providerSelection)) {
                    return null
                }
                if (!state.compareAndSet(capturedState, capturedState.copy(firstSubmit = creating))) return null
                val created = try {
                    checkOpen()
                    val postCheckSelection = currentSharedSelection()
                    val postCheckCatalogs = global.providerCatalogs.value
                    val postCheckClients = global.acpClientsOrNull.value
                    val postCheckEnvironments = global.environments.value
                    if (!creating.matchesIdentity(capturedLocation, postCheckSelection, postCheckClients, postCheckEnvironments.onlineIds())) {
                        clearSlot(creating)
                        return null
                    }
                    val postCheckFrame = projectFrame(
                        capturedState,
                        postCheckSelection,
                        postCheckCatalogs,
                        postCheckClients,
                        postCheckEnvironments,
                    )
                    if (!canSubmit(postCheckFrame) || !creating.matchesSelection(postCheckFrame.settings.providerSelection)) {
                        clearSlot(creating)
                        return null
                    }
                    // G45 has no client idempotency key. Propagate Unconfirmed; never replay creation.
                    when (val result = backend.spawnSession(SessionSpawnRequest(cwd = cwd, providerConfig = provider))) {
                        is SessionSpawnResult.Created -> result
                        is SessionSpawnResult.Rejected -> error("Could not create the session: ${result.reason}.")
                    }
                } catch (failure: Throwable) {
                    clearSlot(creating)
                    throw failure
                }
                try {
                    checkOpen()
                } catch (failure: Throwable) {
                    clearSlot(creating)
                    throw failure
                }
                intent = FirstSubmitSlot.PendingRoot(
                    cwd = cwd,
                    locationRevision = capturedLocation.revision,
                    provider = provider,
                    capturedSelection = capturedSelection,
                    followWorkspace = creating.followWorkspace,
                    followProvider = creating.followProvider,
                    legacyReference = creating.legacyReference,
                    rootAgentId = created.rootAgentId,
                    initialRevertClock = created.initialRevertClock,
                    commandId = Uuid.random().toString(),
                    draftRevision = captured.revision,
                )
                var registered = false
                state.update { current ->
                    if (current.closed) {
                        registered = false
                        current
                    } else if (current.firstSubmit === creating) {
                        if (creating.matchesIdentity(
                                current.location,
                                currentSharedSelection(),
                                global.acpClientsOrNull.value,
                                global.environments.value.onlineIds(),
                            )
                        ) {
                            registered = true
                            current.copy(firstSubmit = intent)
                        } else {
                            registered = false
                            current.copy(firstSubmit = null)
                        }
                    } else {
                        registered = false
                        current
                    }
                }
                persisted = open(intent.rootAgentId)
                checkOpen()
                if (!registered) return persisted
                val verified = verifyActivePendingRoot(intent) ?: return persisted
                if (!canAutoSendFirstSubmit(
                        intent,
                        verified.location,
                        capturedLocation.revision,
                        verified.selection,
                        verified.catalogs,
                        verified.acpClients,
                        verified.environments.onlineIds(),
                    )
                ) {
                    return persisted
                }
            } else {
                // Retry with a known creation receipt: never evaluate draft preferences,
                // recalculate Automatic, or call G45 again.
                intent = if (existing.draftRevision == captured.revision) {
                    existing
                } else {
                    existing.copy(commandId = Uuid.random().toString(), draftRevision = captured.revision)
                }
                checkOpen()
                var updated = false
                state.update { current ->
                    if (current.closed || current.firstSubmit !== existing) {
                        updated = false
                        current
                    } else if (!existing.matchesIdentity(
                            current.location,
                            currentSharedSelection(),
                            global.acpClientsOrNull.value,
                            global.environments.value.onlineIds(),
                        )
                    ) {
                        updated = false
                        current.copy(firstSubmit = null)
                    } else {
                        updated = true
                        if (intent === existing) current else current.copy(firstSubmit = intent)
                    }
                }
                if (!updated) return null
                if (intent.followProvider && intent.legacyReference != null &&
                    !intent.legacyReferenceResolvesToCaptured(capturedCatalogs)
                ) {
                    return null
                }
                persisted = open(intent.rootAgentId)
                if (verifyActivePendingRoot(intent) == null) return persisted
                val boundSettings = views.readyBoundSettingsForFirstSubmit(intent.rootAgentId, intent.initialRevertClock)
                val verified = verifyActivePendingRoot(intent) ?: return persisted
                if (boundSettings == null ||
                    !matchesBoundRunner(boundSettings, intent.provider) ||
                    !isBoundRunnerValid(boundSettings, verified.catalogs, verified.acpClients, verified.environments) ||
                    (intent.followProvider && intent.legacyReference != null &&
                        !intent.legacyReferenceResolvesToCaptured(verified.catalogs))
                ) {
                    return persisted
                }
            }
            backend.admitFirstSubmit(
                intent.rootAgentId,
                TurnControlRequests.Submit(
                    intent.commandId,
                    listOf(ContentItem.InputText(captured.text.trim())),
                    intent.initialRevertClock,
                ),
            )
            var consumedLocation: DraftLocation? = null
            state.update { current ->
                if (current.closed || current.firstSubmit !== intent) {
                    consumedLocation = null
                    current
                } else if (!intent.matchesIdentity(
                        current.location,
                        currentSharedSelection(),
                        global.acpClientsOrNull.value,
                        global.environments.value.onlineIds(),
                    )
                ) {
                    consumedLocation = null
                    current.copy(firstSubmit = null)
                } else {
                    consumedLocation = current.location
                    current.copy(firstSubmit = null)
                }
            }
            val acceptedLocation = consumedLocation ?: return persisted
            if (!composer.clear(intent.draftRevision)) return persisted
            if (intent.provider !is LlmConfig.Acp && acceptedLocation.revision == capturedLocation.revision) {
                state.update { current ->
                    if (current.closed || current.location != acceptedLocation || current.firstSubmit != null) {
                        current
                    } else if (!current.location.isLocationOverridden) {
                        val target = resolveDefaultLocation(currentSharedSelection(), global.environments.value.onlineIds())
                        val next = current.location
                            .next(target.environmentId, target.path)
                            .copy(
                                providerOverride = null,
                                followedWorkspace = target.followedWorkspace,
                                pathFromHomeExpansion = false,
                            )
                        current.copy(location = next)
                    } else {
                        val selection = currentSharedSelection()
                        val target = resolveDefaultLocation(selection, global.environments.value.onlineIds())
                        val resetPath = resetPathForEnvironment(current.location.environmentId, selection)
                        val nextOverride = when {
                            current.location.locationOverride is DraftLocationOverride.Environment ->
                                DraftLocationOverride.Environment(
                                    current.location.environmentId,
                                    path = resetPath.takeUnless { it == "~" },
                                )
                            target.environmentId != current.location.environmentId ->
                                DraftLocationOverride.Environment(
                                    current.location.environmentId,
                                    path = resetPath.takeUnless { it == "~" },
                                )
                            else -> null
                        }
                        val next = current.location
                            .next(current.location.environmentId, resetPath)
                            .copy(
                                providerOverride = null,
                                locationOverride = nextOverride,
                                locationEditedBlankPath = false,
                                localOverrideModified = true,
                                followedWorkspace = if (nextOverride == null) target.followedWorkspace else null,
                                pathFromHomeExpansion = false,
                            )
                        current.copy(location = next)
                    }
                }
            }
            return persisted
        } finally {
            submission.unlock()
        }
    }

    override fun close() {
        state.update { it.copy(firstSubmit = null, closed = true) }
        composer.close()
        composerScope.cancel()
    }
}

private fun List<EnvironmentDescriptor>.onlineIds(): Set<String> =
    filter { it.status == EnvironmentStatus.Online }.mapTo(mutableSetOf()) { it.environmentId.value }
