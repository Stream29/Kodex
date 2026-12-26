package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerLifecycle
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerOwnerId
import io.github.stream29.kodex.frontend.component.composer.viewmodel.contract.ComposerViewModel
import io.github.stream29.kodex.app.runtimeconfiguration.hasOnlineAcpClient
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.DraftProviderSelection
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionDraftSettings
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionLocalOverrides
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.chooseGemini
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.app.settings.contract.llmProviderFor
import io.github.stream29.kodex.app.settings.contract.responsesProviderFor
import io.github.stream29.kodex.frontend.component.composer.viewmodel.agent.createComposerDraft
import io.github.stream29.kodex.frontend.component.application.viewmodel.newsession.NewSessionDraftPort
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EffectiveSharedSettings
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SharedRunnerDefault
import io.github.stream29.kodex.rpc.models.TurnControlRequests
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
    val defaultEnvironmentId: String?,
    val defaultRunner: SharedRunnerDefault?,
)

private fun EffectiveSharedSettings.draftSelection(): SharedDraftSelection =
    SharedDraftSelection(
        defaultEnvironmentId = defaultEnvironment.selected,
        defaultRunner = defaultRunner.selected,
    )

private data class HomeResolutionTarget(
    val environmentId: String,
    val revision: Long,
)

private sealed interface FirstSubmitSlot {
    val provider: AgentProviderSelection
    val inheritedResponses: SharedRunnerDefault.Responses?

    data class Creating(
        override val provider: AgentProviderSelection,
        override val inheritedResponses: SharedRunnerDefault.Responses?,
    ) : FirstSubmitSlot

    data class PendingRoot(
        override val provider: AgentProviderSelection,
        override val inheritedResponses: SharedRunnerDefault.Responses?,
        val rootAgentId: AgentId,
        val initialRevertClock: RevertClock,
        val commandId: String,
        val draftRevision: Long,
    ) : FirstSubmitSlot
}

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
    private val sharedSelection: StateFlow<SharedDraftSelection> =
        global.sharedSnapshots.projectState { it.effective.draftSelection() }
    private val seedEnvironmentId = defaultEnvironment(
        global.sharedSnapshots.value.effective.draftSelection(),
        global.environments.value.onlineIds(),
    )
    private val submission = Mutex()
    private var userInteracted: Boolean = false
    private val homeRetry = MutableStateFlow(0L)

    private data class DraftLocation(
        val environmentId: String,
        val path: String,
        val revision: Long,
        val providerOverride: DraftProviderSelection? = null,
        val environmentEdited: Boolean = false,
        val localOverrideModified: Boolean = false,
    ) {
        val cwd: AgentCwd? get() = environmentId.takeIf(String::isNotBlank)?.let { id ->
            path.takeIf(String::isNotBlank)?.let { AgentCwd(id, it) }
        }

        fun homeTarget(): HomeResolutionTarget? =
            if (path == "~" && environmentId.isNotBlank()) HomeResolutionTarget(environmentId, revision) else null

        fun toLocalOverrides(): NewSessionLocalOverrides = NewSessionLocalOverrides(
            explicitLocation = if (environmentEdited) cwd else null,
            providerOverride = (providerOverride as? DraftProviderSelection.Selected)?.configuration,
        )
    }

    private data class DraftState(
        val location: DraftLocation,
        val firstSubmit: FirstSubmitSlot? = null,
        val closed: Boolean = false,
    )

    private val state = MutableStateFlow(
        DraftState(DraftLocation(seedEnvironmentId, defaultPath(seedEnvironmentId), 0)),
    )
    private val location: StateFlow<DraftLocation> = state.projectState { it.location }
    private val owner = SupervisorJob(requireNotNull(ownerScope.coroutineContext[Job]) {
        "A draft requires an explicit coroutine owner."
    })
    private val composerScope = CoroutineScope(ownerScope.coroutineContext + owner)
    override val providerCatalog: StateFlow<List<ProviderCatalogEntry>> = global.providerCatalogs
    override val environmentId: StateFlow<String> = location.projectState { it.environmentId }
    override val environments: StateFlow<List<EnvironmentDescriptor>> = global.environments
    override val localOverrides: StateFlow<NewSessionLocalOverrides?> =
        location.projectState { loc -> if (!loc.localOverrideModified) null else loc.toLocalOverrides() }
    override val settings: StateFlow<NewSessionDraftSettings> =
        combine(global.newSessionDefaults, location, ::project)
            .stateIn(composerScope, SharingStarted.Eagerly, project(global.newSessionDefaults.value, location.value))
    override val hasMatchingPendingFirstSubmit: StateFlow<Boolean> =
        combine(state, sharedSelection) { current, selection ->
            !current.closed &&
                current.firstSubmit is FirstSubmitSlot.PendingRoot &&
                current.firstSubmit.matches(current.location, selection)
        }.stateIn(composerScope, SharingStarted.Eagerly, false)

    private fun project(defaults: KodexNewSessionSettings, loc: DraftLocation): NewSessionDraftSettings =
        NewSessionDraftSettings(
            cwd = loc.cwd,
            providerSelection = providerFor(defaults, loc),
        )

    override val composer: ComposerViewModel = createComposerDraft(ComposerOwnerId("session-draft"), composerScope)

    init {
        owner.invokeOnCompletion { close() }
        composerScope.launch {
            combine(
                sharedSelection,
                state,
                environments.projectState { it.onlineIds() },
            ) { _, _, _ -> Unit }.collect {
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
        global.sharedSnapshots.value.effective.draftSelection()

    private fun reconcileState() {
        state.update { current ->
            if (current.closed) return@update current
            val selection = currentSharedSelection()
            val online = global.environments.value.onlineIds()
            val activeSlot = current.firstSubmit?.takeIf { it.matches(current.location, selection) }
            if (activeSlot != null) return@update current
            val loc = current.location
            val reconciledLocation = if (loc.environmentEdited) {
                loc
            } else {
                val targetEnvId = defaultEnvironment(selection, online)
                if (targetEnvId == loc.environmentId) {
                    loc
                } else {
                    loc.next(targetEnvId, defaultPath(targetEnvId)).copy(
                        providerOverride = if (loc.providerOverride != null) {
                            loc.providerAfterMove(selection, targetEnvId)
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

    private fun defaultEnvironment(selection: SharedDraftSelection, online: Set<String>): String =
        selection.defaultEnvironmentId ?: preferredEnvironmentId.takeIf { it in online }.orEmpty()

    private fun providerFor(defaults: KodexNewSessionSettings, location: DraftLocation): DraftProviderSelection =
        location.providerOverride ?: when (val provider = defaults.providerConfig) {
            is AgentProviderSelection.Responses -> if (provider.providerId == null) {
                DraftProviderSelection.Unselected
            } else DraftProviderSelection.Selected(provider)
            is AgentProviderConfig.Gemini -> DraftProviderSelection.Selected(provider)
            is AgentProviderConfig.Acp -> if (defaults.defaultEnvironmentId == null ||
                defaults.defaultEnvironmentId == location.environmentId
            ) {
                DraftProviderSelection.Selected(provider)
            } else DraftProviderSelection.Unselected
        }

    private fun DraftLocation.hasAcpSelection(selection: SharedDraftSelection): Boolean =
        when (val override = providerOverride) {
            null -> selection.defaultRunner is SharedRunnerDefault.Acp &&
                (selection.defaultEnvironmentId == null || selection.defaultEnvironmentId == environmentId)
            is DraftProviderSelection.Selected -> override.configuration is AgentProviderConfig.Acp
            DraftProviderSelection.Unselected -> false
        }

    private fun DraftLocation.providerAfterMove(
        selection: SharedDraftSelection,
        targetEnvironment: String,
    ): DraftProviderSelection? =
        if (targetEnvironment != environmentId && hasAcpSelection(selection)) {
            DraftProviderSelection.Unselected
        } else {
            providerOverride
        }

    private fun defaultPath(environmentId: String): String = when {
        environmentId.isEmpty() -> ""
        environmentId == seedEnvironmentId && initialWorkingDirectory.isNotBlank() &&
            (preferredEnvironmentId.isBlank() || environmentId == preferredEnvironmentId) -> initialWorkingDirectory
        else -> "~"
    }

    private fun DraftLocation.next(environmentId: String, path: String): DraftLocation {
        check(revision < Long.MAX_VALUE) { "Working directory revisions exhausted." }
        return copy(environmentId = environmentId, path = path, revision = revision + 1)
    }

    private fun DraftLocation.withProvider(
        selection: AgentProviderSelection,
        effective: EffectiveSharedSettings,
        catalogs: List<ProviderCatalogEntry>,
    ): DraftLocation {
        val selected = DraftProviderSelection.Selected(selection)
        val current = providerFor(effective.newSessionDefaults(catalogs), this)
        val target = if (current == selected) this else next(environmentId, path)
        return target.copy(providerOverride = selected, environmentEdited = true, localOverrideModified = true)
    }

    private fun FirstSubmitSlot.matches(
        current: DraftLocation,
        selection: SharedDraftSelection,
    ): Boolean {
        if (!current.environmentEdited) {
            val targetEnvId = selection.defaultEnvironmentId ?: preferredEnvironmentId
            if (targetEnvId != current.environmentId) return false
        }
        val override = current.providerOverride
        if (override != null) {
            return (override as? DraftProviderSelection.Selected)?.configuration == provider
        }
        return when (val requested = provider) {
            is AgentProviderSelection.Responses ->
                inheritedResponses != null && selection.defaultRunner == inheritedResponses
            is AgentProviderConfig.Acp -> {
                val runner = selection.defaultRunner as? SharedRunnerDefault.Acp ?: return false
                runner.clientConfigId == requested.clientConfigId &&
                    runner.opts == requested.configOverrides &&
                    (selection.defaultEnvironmentId == null || selection.defaultEnvironmentId == current.environmentId)
            }
            is AgentProviderConfig.Gemini -> false
        }
    }

    private fun DraftState.withUpdatedLocation(
        nextLocation: DraftLocation,
        selection: SharedDraftSelection,
        allowHomeExpansion: Boolean = false,
    ): DraftState {
        val keptSlot = firstSubmit?.takeIf { slot ->
            val sameLocation = nextLocation.environmentId == location.environmentId && (
                nextLocation.path == location.path ||
                    (allowHomeExpansion && location.path == "~")
                )
            sameLocation &&
                slot.matches(location, selection) &&
                slot.matches(nextLocation, selection)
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
            val explicit = overrides.explicitLocation
            val nextEnvId = explicit?.environmentId?.trim()?.takeIf(String::isNotBlank) ?: loc.environmentId
            val nextPath = explicit?.path?.takeIf(String::isNotBlank) ?: loc.path
            val nextEnvEdited = explicit != null || loc.environmentEdited
            val nextProvider = overrides.providerOverride?.let { DraftProviderSelection.Selected(it) }
                ?: loc.providerOverride
            val nextLocation = loc.next(nextEnvId, nextPath).copy(
                environmentEdited = nextEnvEdited,
                providerOverride = nextProvider,
            )
            current.withUpdatedLocation(nextLocation, currentSharedSelection())
        }
    }

    private fun checkOpen() {
        check(!state.value.closed) { "The draft is closed." }
        owner.ensureActive()
    }

    override suspend fun <F> editDefaults(
        select: (KodexNewSessionSettings) -> F,
        replace: (KodexNewSessionSettings) -> KodexNewSessionSettings,
    ) {
        checkOpen()
        check(global.editField(select, replace, ::checkOpen)) {
            "The edited field changed. Review the latest value."
        }
    }

    override suspend fun <F> editResponses(
        select: (AgentProviderSelection.Responses) -> F,
        replace: (AgentProviderSelection.Responses) -> AgentProviderSelection.Responses,
    ) {
        checkOpen()
        userInteracted = true
        val before = state.value.location
        if (before.providerOverride == null) {
            val defaults = global.sharedSnapshots.value.effective.newSessionDefaults(global.providerCatalogs.value)
            val provider = defaults.providerConfig as? AgentProviderSelection.Responses
            check(provider?.providerId != null) { "Select a Responses provider first." }
            super<NewSessionDraftPort>.editResponses(select, replace)
        } else {
            val provider = (before.providerOverride as? DraftProviderSelection.Selected)?.configuration
            check(provider is AgentProviderSelection.Responses) { "Select a Responses provider first." }
            val replacement = replace(provider)
            val boundId = replacement.providerId ?: provider.providerId
            if (boundId != null) {
                selectProvider(before.cwd, replacement.bind(boundId))
            } else {
                state.update { current ->
                    check(!current.closed) { "The draft is closed." }
                    check(current.location.cwd == before.cwd) { "The workspace changed. Select a provider again." }
                    val effective = global.sharedSnapshots.value.effective
                    val nextLocation = current.location.withProvider(replacement, effective, global.providerCatalogs.value)
                    current.withUpdatedLocation(nextLocation, effective.draftSelection())
                }
            }
        }
    }

    override fun selectProvider(expectedCwd: AgentCwd?, configuration: AgentProviderConfig) {
        checkOpen()
        userInteracted = true
        val selection: AgentProviderSelection = when (configuration) {
            is AgentProviderConfig.Acp -> configuration
            is AgentProviderConfig.Gemini -> configuration
            is AgentProviderConfig.Responses -> configuration.toSelection()
        }
        state.update { current ->
            check(!current.closed) { "The draft is closed." }
            check(current.location.cwd == expectedCwd) { "The workspace changed. Select a provider again." }
            val effective = global.sharedSnapshots.value.effective
            // An explicit choice pins the current location, rather than following new global defaults.
            val nextLocation = current.location.withProvider(selection, effective, global.providerCatalogs.value)
            current.withUpdatedLocation(nextLocation, effective.draftSelection())
        }
    }

    override fun updateWorkingDirectory(path: String) {
        checkOpen()
        userInteracted = true
        state.update { current ->
            check(!current.closed) { "The draft is closed." }
            val loc = current.location
            val edited = loc.environmentId.isNotBlank()
            val nextLocation = loc.next(loc.environmentId, path).copy(
                environmentEdited = edited,
                localOverrideModified = loc.localOverrideModified || edited,
            )
            current.withUpdatedLocation(nextLocation, currentSharedSelection())
        }
    }

    override fun updateEnvironmentAndDirectory(environmentId: String, path: String) {
        checkOpen()
        val normalized = environmentId.trim()
        if (normalized.isEmpty()) return
        userInteracted = true
        state.update { current ->
            check(!current.closed) { "The draft is closed." }
            val loc = current.location
            val selection = currentSharedSelection()
            val nextLocation = loc.next(normalized, path).copy(
                environmentEdited = true,
                localOverrideModified = true,
                providerOverride = loc.providerAfterMove(selection, normalized),
            )
            current.withUpdatedLocation(nextLocation, selection)
        }
    }

    override suspend fun selectEnvironment(environmentId: String) {
        checkOpen()
        val normalized = environmentId.trim()
        if (normalized.isEmpty()) return
        userInteracted = true
        var explicitRetry = false
        state.update { current ->
            check(!current.closed) { "The draft is closed." }
            val previous = current.location
            val selection = currentSharedSelection()
            val nextLocation = if (previous.environmentId == normalized) {
                explicitRetry = previous.path == "~"
                previous.copy(environmentEdited = true, localOverrideModified = true)
            } else {
                explicitRetry = false
                previous.next(normalized, "~").copy(
                    environmentEdited = true,
                    localOverrideModified = true,
                    providerOverride = previous.providerAfterMove(selection, normalized),
                )
            }
            current.withUpdatedLocation(nextLocation, selection)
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
                    current.location.copy(path = validated.path),
                    currentSharedSelection(),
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

    private fun verifyActivePendingRoot(intent: FirstSubmitSlot.PendingRoot): Pair<DraftLocation, EffectiveSharedSettings>? {
        checkOpen()
        val current = state.value
        if (current.closed || current.firstSubmit !== intent) return null
        val effective = global.sharedSnapshots.value.effective
        if (!intent.matches(current.location, effective.draftSelection())) {
            clearSlot(intent)
            return null
        }
        val composerState = composer.state.value
        if (composerState.lifecycle != ComposerLifecycle.Open || composerState.revision != intent.draftRevision) {
            return null
        }
        return current.location to effective
    }

    private fun canAutoSendFirstSubmit(
        intent: FirstSubmitSlot.PendingRoot,
        currentLocation: DraftLocation,
        capturedLocationRevision: Long,
        effective: EffectiveSharedSettings,
    ): Boolean {
        if (currentLocation.revision != capturedLocationRevision) return false
        val selection = effective.draftSelection()
        if (!currentLocation.environmentEdited &&
            defaultEnvironment(selection, global.environments.value.onlineIds()) != currentLocation.environmentId
        ) {
            return false
        }
        val instantSelection = currentLocation.providerOverride
            ?: providerFor(effective.newSessionDefaults(global.providerCatalogs.value), currentLocation)
        return (instantSelection as? DraftProviderSelection.Selected)?.configuration == intent.provider
    }

    private fun isBoundRunnerValid(boundSettings: KodexAgentSettings): Boolean =
        when (val runner = boundSettings.runner.providerConfig) {
            is AgentProviderConfig.Responses ->
                global.providerCatalogs.value.responsesProviderFor(runner.providerId)?.chooseResponses(
                    model = runner.model,
                    reasoningEffort = runner.reasoningEffort,
                    serviceTier = runner.serviceTier,
                ) != null
            is AgentProviderConfig.Gemini ->
                global.providerCatalogs.value.llmProviderFor(runner.providerId)
                    ?.chooseGemini(runner.model, runner.reasoningEffort) != null
            is AgentProviderConfig.Acp ->
                global.acpClientsOrNull.value.orEmpty().hasOnlineAcpClient(
                    global.environments.value,
                    boundSettings.cwd.environmentId,
                    runner.clientConfigId,
                )
        }

    override suspend fun <T> submit(
        expectedRevision: Long,
        canSubmit: (NewSessionDraftSettings) -> Boolean,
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
            var capturedEffective = global.sharedSnapshots.value.effective
            var capturedState = state.value
            var previous: FirstSubmitSlot.PendingRoot? = null
            state.update { current ->
                if (current.closed) {
                    capturedState = current
                    previous = null
                    return@update current
                }
                val effective = global.sharedSnapshots.value.effective
                val selection = effective.draftSelection()
                val matching = (current.firstSubmit as? FirstSubmitSlot.PendingRoot)
                    ?.takeIf { it.matches(current.location, selection) }
                if (matching != null) {
                    capturedEffective = effective
                    capturedState = current
                    previous = matching
                    current
                } else if (current.firstSubmit != null) {
                    val cleared = current.copy(firstSubmit = null)
                    capturedEffective = effective
                    capturedState = cleared
                    previous = null
                    cleared
                } else {
                    capturedEffective = effective
                    capturedState = current
                    previous = null
                    current
                }
            }
            checkOpen()
            val capturedLocation = capturedState.location
            val capturedSelection = capturedEffective.draftSelection()
            val intent: FirstSubmitSlot.PendingRoot
            val persisted: T
            val existing = previous
            if (existing == null) {
                if (!capturedLocation.environmentEdited &&
                    defaultEnvironment(capturedSelection, global.environments.value.onlineIds()) != capturedLocation.environmentId
                ) {
                    return null
                }
                val defaults = capturedEffective.newSessionDefaults(global.providerCatalogs.value)
                val snapshot = project(defaults, capturedLocation)
                if (!canSubmit(snapshot)) return null
                val cwd = snapshot.cwd ?: return null
                val provider = snapshot.providerConfig ?: return null
                val inheritedResponses = if (capturedLocation.providerOverride == null &&
                    provider is AgentProviderSelection.Responses
                ) {
                    capturedSelection.defaultRunner as? SharedRunnerDefault.Responses ?: return null
                } else null
                val creating = FirstSubmitSlot.Creating(
                    provider = provider,
                    inheritedResponses = inheritedResponses,
                )
                val preCheckSelection = currentSharedSelection()
                if (!creating.matches(capturedLocation, preCheckSelection)) return null
                if (!capturedLocation.environmentEdited &&
                    defaultEnvironment(preCheckSelection, global.environments.value.onlineIds()) != capturedLocation.environmentId
                ) {
                    return null
                }
                if (!state.compareAndSet(capturedState, capturedState.copy(firstSubmit = creating))) return null
                val created = try {
                    checkOpen()
                    val postCheckSelection = currentSharedSelection()
                    if (!creating.matches(capturedLocation, postCheckSelection) ||
                        (!capturedLocation.environmentEdited &&
                            defaultEnvironment(postCheckSelection, global.environments.value.onlineIds()) != capturedLocation.environmentId)
                    ) {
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
                    provider = provider,
                    inheritedResponses = inheritedResponses,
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
                        if (creating.matches(current.location, currentSharedSelection())) {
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
                val (activeLocation, activeEffective) = verifyActivePendingRoot(intent) ?: return persisted
                if (!canAutoSendFirstSubmit(intent, activeLocation, capturedLocation.revision, activeEffective)) {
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
                    } else if (!existing.matches(current.location, currentSharedSelection())) {
                        updated = false
                        current.copy(firstSubmit = null)
                    } else {
                        updated = true
                        if (intent === existing) current else current.copy(firstSubmit = intent)
                    }
                }
                if (!updated) return null
                persisted = open(intent.rootAgentId)
                if (verifyActivePendingRoot(intent) == null) return persisted
                val boundSettings = views.readyBoundSettingsForFirstSubmit(intent.rootAgentId, intent.initialRevertClock)
                if (verifyActivePendingRoot(intent) == null) return persisted
                if (boundSettings == null || !isBoundRunnerValid(boundSettings)) return persisted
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
                } else if (!intent.matches(current.location, currentSharedSelection())) {
                    consumedLocation = null
                    current.copy(firstSubmit = null)
                } else {
                    consumedLocation = current.location
                    current.copy(firstSubmit = null)
                }
            }
            val acceptedLocation = consumedLocation ?: return persisted
            if (!composer.clear(intent.draftRevision)) return persisted
            if (intent.provider !is AgentProviderConfig.Acp && acceptedLocation.revision == capturedLocation.revision) {
                state.update { current ->
                    if (current.closed || current.location != acceptedLocation || current.firstSubmit != null) {
                        current
                    } else {
                        val next = current.location
                            .next(current.location.environmentId, defaultPath(current.location.environmentId))
                            .copy(localOverrideModified = current.location.localOverrideModified || current.location.environmentEdited)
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
