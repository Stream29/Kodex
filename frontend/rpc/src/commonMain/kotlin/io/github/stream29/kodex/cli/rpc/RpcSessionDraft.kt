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
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlRequests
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
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlin.uuid.Uuid

private data class PendingFirstSubmit(
    val rootAgentId: AgentId,
    val initialRevertClock: RevertClock,
    val commandId: String,
    val draftRevision: Long,
    val cwd: AgentCwd,
    val provider: AgentProviderSelection,
    val locationRevision: Long,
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
    private val pendingFirstSubmit = MutableStateFlow<PendingFirstSubmit?>(null)
    private val preferredEnvironmentId = initialEnvironmentId.trim()
    private val seedDefaults = global.settings.value.newSession
    private val seedEnvironmentId = defaultEnvironment(seedDefaults, global.environments.value.onlineIds())
    private val submission = Mutex()
    private var userInteracted: Boolean = false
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

        fun toLocalOverrides(): NewSessionLocalOverrides = NewSessionLocalOverrides(
            explicitLocation = if (environmentEdited) cwd else null,
            providerOverride = (providerOverride as? DraftProviderSelection.Selected)?.configuration,
        )
    }
    private val location = MutableStateFlow(
        DraftLocation(seedEnvironmentId, defaultPath(seedEnvironmentId), 0),
    )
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
        combine(global.settings.projectState { it.newSession }, location, ::project)
            .stateIn(composerScope, SharingStarted.Eagerly, project(global.settings.value.newSession, location.value))
    override val hasMatchingPendingFirstSubmit: StateFlow<Boolean> =
        combine(
            pendingFirstSubmit,
            location,
            global.settings.projectState { it.newSession },
        ) { pending, currentLocation, defaults ->
            pending != null && pending.matches(currentLocation, defaults)
        }.stateIn(composerScope, SharingStarted.Eagerly, false)

    private fun project(defaults: KodexNewSessionSettings, loc: DraftLocation): NewSessionDraftSettings =
        NewSessionDraftSettings(
            cwd = loc.cwd,
            providerSelection = providerFor(defaults, loc),
        )

    override val composer: ComposerViewModel = createComposerDraft(ComposerOwnerId("session-draft"), composerScope)
    private var closed = false

    init {
        owner.invokeOnCompletion { close() }
        composerScope.launch {
            combine(environments, global.settings.projectState { it.newSession }) { environments, defaults ->
                environments.onlineIds() to defaults
            }.distinctUntilChanged().collectLatest { (online, defaults) ->
                val current = reconcileEnvironment(online, defaults)
                pendingFirstSubmit.update { it?.takeIf { pending -> pending.matches(location.value, defaults) } }
                resolveHome(current)
            }
        }
    }

    private fun reconcileEnvironment(online: List<String>, defaults: KodexNewSessionSettings): DraftLocation {
        while (true) {
            val before = location.value
            // A selected workspace remains the target when its daemon disconnects.
            if (before.environmentEdited) return before
            val environmentId = defaultEnvironment(defaults, online)
            if (environmentId == before.environmentId) return before
            val next = before.next(environmentId, defaultPath(environmentId))
                .copy(providerOverride = if (before.providerOverride != null) {
                    before.providerAfterMove(defaults, environmentId)
                } else null)
            if (location.compareAndSet(before, next)) return next
        }
    }

    private fun defaultEnvironment(defaults: KodexNewSessionSettings, online: List<String>): String =
        defaults.defaultEnvironmentId ?: chooseEnvironment(online, preferredEnvironmentId)

    private fun providerFor(defaults: KodexNewSessionSettings, location: DraftLocation): DraftProviderSelection =
        location.providerOverride ?: when (val provider = defaults.providerConfig) {
            is AgentProviderSelection.Responses, is AgentProviderConfig.Gemini -> DraftProviderSelection.Selected(provider)
            is AgentProviderConfig.Acp -> if (defaults.defaultEnvironmentId == location.environmentId) {
                DraftProviderSelection.Selected(provider)
            } else DraftProviderSelection.Unselected
        }

    private fun DraftLocation.providerAfterMove(defaults: KodexNewSessionSettings, targetEnvironment: String): DraftProviderSelection? {
        val selected = (providerFor(defaults, this) as? DraftProviderSelection.Selected)?.configuration
        return if (selected is AgentProviderConfig.Acp && targetEnvironment != environmentId) {
            DraftProviderSelection.Unselected
        } else providerOverride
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

    private fun DraftLocation.withProvider(selection: AgentProviderSelection): DraftLocation {
        val selected = DraftProviderSelection.Selected(selection)
        val current = providerFor(global.settings.value.newSession, this)
        val target = if (current == selected) this else next(environmentId, path)
        return target.copy(providerOverride = selected, environmentEdited = true, localOverrideModified = true)
    }

    override fun restoreLocalOverrides(overrides: NewSessionLocalOverrides, onlyIfUntouched: Boolean) {
        if (closed || !owner.isActive) return
        if (onlyIfUntouched && userInteracted) return
        if (overrides.isEmpty) return
        var resolvedTarget: DraftLocation? = null
        location.update { current ->
            if (onlyIfUntouched && userInteracted) return@update current
            val explicit = overrides.explicitLocation
            val nextEnvId = explicit?.environmentId?.trim()?.takeIf(String::isNotBlank) ?: current.environmentId
            val nextPath = explicit?.path?.takeIf(String::isNotBlank) ?: current.path
            val nextEnvEdited = explicit != null || current.environmentEdited
            val nextProvider = overrides.providerOverride?.let { DraftProviderSelection.Selected(it) }
                ?: current.providerOverride
            val next = current.next(nextEnvId, nextPath).copy(
                environmentEdited = nextEnvEdited,
                providerOverride = nextProvider,
            )
            if (next.path == "~") resolvedTarget = next
            next
        }
        resolvedTarget?.let { target ->
            composerScope.launch { resolveHome(target) }
        }
    }

    private fun PendingFirstSubmit.matches(
        current: DraftLocation,
        defaults: KodexNewSessionSettings = global.settings.value.newSession,
    ): Boolean =
        // Home expansion alone can change the path without advancing the location revision.
        locationRevision == current.revision && (cwd == current.cwd || cwd.path == "~") &&
            provider == (providerFor(defaults, current) as? DraftProviderSelection.Selected)?.configuration

    private fun checkOpen() {
        check(!closed) { "The draft is closed." }
        owner.ensureActive()
    }

    override suspend fun <F> editDefaults(
        select: (KodexNewSessionSettings) -> F,
        replace: (KodexNewSessionSettings) -> KodexNewSessionSettings,
    ) {
        checkOpen()
        val initial = select(global.settings.value.newSession)
        check(global.settings.editField(initial, { select(it.newSession) }, { it.copy(newSession = replace(it.newSession)) }) {
            checkOpen()
            global.ensureActive()
        }) { "The edited field changed. Review the latest value." }
    }

    override suspend fun <F> editResponses(
        select: (AgentProviderSelection.Responses) -> F,
        replace: (AgentProviderSelection.Responses) -> AgentProviderSelection.Responses,
    ) {
        checkOpen()
        userInteracted = true
        val before = location.value
        if (before.providerOverride == null && global.settings.value.newSession.providerConfig is AgentProviderSelection.Responses) {
            super<NewSessionDraftPort>.editResponses(select, replace)
        } else {
            val provider = (before.providerOverride as? DraftProviderSelection.Selected)?.configuration
            check(provider is AgentProviderSelection.Responses) { "Select a Responses provider first." }
            val replacement = replace(provider)
            val boundId = replacement.providerId ?: provider.providerId
            if (boundId != null) {
                selectProvider(before.cwd, replacement.bind(boundId))
            } else {
                location.update {
                    check(it.cwd == before.cwd) { "The workspace changed. Select a provider again." }
                    it.withProvider(replacement)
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
        location.update {
            check(it.cwd == expectedCwd) { "The workspace changed. Select a provider again." }
            // An explicit choice pins the current location, rather than following new global defaults.
            it.withProvider(selection)
        }
    }

    override fun updateWorkingDirectory(path: String) {
        checkOpen()
        userInteracted = true
        location.update {
            val edited = it.environmentId.isNotBlank()
            it.next(it.environmentId, path).copy(
                environmentEdited = edited,
                localOverrideModified = it.localOverrideModified || edited,
            )
        }
    }

    override fun updateEnvironmentAndDirectory(environmentId: String, path: String) {
        checkOpen()
        val normalized = environmentId.trim()
        if (normalized.isEmpty()) return
        userInteracted = true
        location.update { current ->
            current.next(normalized, path).copy(
                environmentEdited = true,
                localOverrideModified = true,
                providerOverride = current.providerAfterMove(global.settings.value.newSession, normalized),
            )
        }
    }

    override suspend fun selectEnvironment(environmentId: String) {
        checkOpen()
        val normalized = environmentId.trim()
        if (normalized.isEmpty()) return
        userInteracted = true
        val next = location.updateAndGet { previous ->
            if (previous.environmentId == normalized) {
                previous.copy(environmentEdited = true, localOverrideModified = true)
            } else {
                previous.next(normalized, "~").copy(
                    environmentEdited = true,
                    localOverrideModified = true,
                    providerOverride = previous.providerAfterMove(global.settings.value.newSession, normalized),
                )
            }
        }
        resolveHome(next)
    }

    private suspend fun resolveHome(expected: DraftLocation) {
        if (expected.path != "~" || expected.environmentId !in environments.value.onlineIds()) return
        val validated = try {
            backend.validateEnvironmentDirectory(
                expected.environmentId, DirectoryQuery(path = "~", launchBaseDirectory = ""),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!closed && owner.isActive && location.value == expected) {
                reportFailure(
                    IllegalStateException("Could not resolve '~' in environment ${expected.environmentId}: ${failure.frontendDiagnostic()}", failure),
                )
            }
            return
        }
        if (validated is DirectoryValidationResult.Failure && !closed && owner.isActive && location.value == expected) {
            reportFailure(
                IllegalStateException("Could not resolve '~' in environment ${expected.environmentId}: ${validated.reason}"),
            )
        }
        if (validated is DirectoryValidationResult.Directory && validated.path.isNotBlank() && '\u0000' !in validated.path) {
            if (!closed && owner.isActive) {
                location.update { current ->
                    // A successful home lookup is not a user edit; submission may already hold this revision.
                    if (current != expected) current else current.copy(path = validated.path)
                }
            }
        }
    }

    override fun detachFirstSubmit(rootAgentId: AgentId) {
        pendingFirstSubmit.update { it?.takeUnless { pending -> pending.rootAgentId == rootAgentId } }
    }

    private fun matchesDraftForFirstSubmit(intent: PendingFirstSubmit): Boolean =
        intent.matches(location.value, global.settings.value.newSession) &&
            composer.state.value.let { it.lifecycle == ComposerLifecycle.Open && it.revision == intent.draftRevision }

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
            val capturedLocation = location.value
            val defaults = global.settings.value.newSession
            // Drop an obsolete target before deciding between new creation and retrying a known root.
            val previous = pendingFirstSubmit.updateAndGet { it?.takeIf { pending -> pending.matches(capturedLocation, defaults) } }
            val intent: PendingFirstSubmit
            val persisted: T
            if (previous == null) {
                val snapshot = project(defaults, capturedLocation)
                if (!canSubmit(snapshot)) return null
                val cwd = snapshot.cwd ?: return null
                val provider = snapshot.providerConfig ?: return null
                // G45 has no client idempotency key. Propagate Unconfirmed; never replay creation.
                val result = backend.spawnSession(SessionSpawnRequest(
                    cwd = cwd,
                    providerConfig = when (provider) {
                        is AgentProviderConfig.Acp, is AgentProviderConfig.Gemini -> provider
                        is AgentProviderSelection.Responses -> provider.takeIf {
                            it.providerId != null || capturedLocation.providerOverride != null
                        }
                    },
                ))
                intent = when (result) {
                    is SessionSpawnResult.Created -> PendingFirstSubmit(
                        result.rootAgentId, result.initialRevertClock, Uuid.random().toString(),
                        captured.revision, cwd, provider, capturedLocation.revision,
                    )
                    is SessionSpawnResult.Rejected -> error("Could not create the session: ${result.reason}.")
                }
                checkOpen()
                if (!pendingFirstSubmit.compareAndSet(null, intent)) return null
                persisted = open(intent.rootAgentId)
                checkOpen()
                if (pendingFirstSubmit.value != intent) return null
                if (!matchesDraftForFirstSubmit(intent)) return persisted
            } else {
                // Retry with a known creation receipt: never evaluate draft preferences,
                // recalculate Automatic, or call G45 again.
                intent = if (previous.draftRevision == captured.revision) {
                    previous
                } else {
                    previous.copy(commandId = Uuid.random().toString(), draftRevision = captured.revision)
                }
                checkOpen()
                if (!pendingFirstSubmit.compareAndSet(previous, intent)) return null
                persisted = open(intent.rootAgentId)
                checkOpen()
                if (pendingFirstSubmit.value != intent) return null
                if (!matchesDraftForFirstSubmit(intent)) return persisted
                val boundSettings = views.readyBoundSettingsForFirstSubmit(intent.rootAgentId, intent.initialRevertClock)
                checkOpen()
                if (pendingFirstSubmit.value != intent) return null
                if (!matchesDraftForFirstSubmit(intent)) return persisted
                if (boundSettings == null || !isBoundRunnerValid(boundSettings)) return persisted
            }
            backend.admitFirstSubmit(intent.rootAgentId, TurnControlRequests.Submit(
                intent.commandId, listOf(ContentItem.InputText(captured.text.trim())), intent.initialRevertClock,
            ))
            if (!pendingFirstSubmit.compareAndSet(intent, null)) return persisted
            val current = location.value
            if (!intent.matches(current) || !composer.clear(intent.draftRevision)) return persisted
            if (intent.provider !is AgentProviderConfig.Acp) {
                val next = current.next(current.environmentId, defaultPath(current.environmentId))
                    .copy(localOverrideModified = current.localOverrideModified || current.environmentEdited)
                if (location.compareAndSet(current, next)) composerScope.launch { resolveHome(next) }
            }
            return persisted
        } finally {
            submission.unlock()
        }
    }


    override fun close() {
        closed = true
        pendingFirstSubmit.value = null
        composer.close()
        composerScope.cancel()
    }
}

private fun List<EnvironmentDescriptor>.onlineIds(): List<String> =
    filter { it.status == EnvironmentStatus.Online }.map { it.environmentId.value }

private fun chooseEnvironment(online: List<String>, preferred: String): String =
    preferred.takeIf { it in online } ?: online.firstOrNull().orEmpty()
