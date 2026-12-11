@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.agent.contract.ComposerDependencies
import io.github.stream29.kodex.app.agent.contract.ComposerFailureReporter
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerRequestInputPort
import io.github.stream29.kodex.app.agent.contract.ComposerRequestInputPresentation
import io.github.stream29.kodex.app.agent.contract.ComposerRuntimePort
import io.github.stream29.kodex.app.agent.contract.ComposerSubmitPort
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.session.contract.DraftProviderSelection
import io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.cli.agent.createComposerViewModel
import io.github.stream29.kodex.cli.newsession.NewSessionDraftPort
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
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
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

public actual class RpcSessionDraft actual constructor(
    private val initialWorkingDirectory: String,
    private val views: RpcSessionViews,
    private val global: RpcGlobalSettings,
    ownerScope: CoroutineScope,
    initialEnvironmentId: String,
) : NewSessionDraftPort {
    private val preferredEnvironmentId = initialEnvironmentId.trim()
    private val seedDefaults = global.settings.value.newSession
    private val seedEnvironmentId = defaultEnvironment(seedDefaults, global.environments.value.onlineIds())
    private val submission = Mutex()
    private data class DraftLocation(
        val environmentId: String,
        val path: String,
        val revision: Long,
        val lastEnvironmentId: String,
        val providerOverride: DraftProviderSelection? = null,
        val environmentEdited: Boolean = false,
    ) {
        val cwd: AgentCwd? get() = environmentId.takeIf(String::isNotBlank)?.let { id ->
            path.takeIf(String::isNotBlank)?.let { AgentCwd(id, it) }
        }
    }
    private val location = MutableStateFlow(
        DraftLocation(seedEnvironmentId, defaultPath(seedEnvironmentId), 0,
            seedEnvironmentId.ifEmpty { preferredEnvironmentId }),
    )
    private val owner = SupervisorJob(requireNotNull(ownerScope.coroutineContext[Job]) {
        "A draft requires an explicit coroutine owner."
    })
    private val composerScope = CoroutineScope(ownerScope.coroutineContext + owner)
    actual override val providerCatalog: StateFlow<List<ProviderCatalogEntry>> = global.providerCatalogs
    actual override val environmentId: StateFlow<String> = location.projectState { it.environmentId }
    actual override val environments: StateFlow<List<EnvironmentDescriptor>> = global.environments
    actual override val settings: StateFlow<NewSessionDraftSettings> =
        combine(global.settings.projectState { it.newSession }, location, ::project)
            .stateIn(composerScope, SharingStarted.Eagerly, project(global.settings.value.newSession, location.value))

    private fun project(defaults: KodexNewSessionSettings, loc: DraftLocation): NewSessionDraftSettings =
        NewSessionDraftSettings(
            cwd = loc.cwd,
            providerSelection = providerFor(defaults, loc),
            requestUserInputMode = defaults.requestUserInputMode,
        )

    actual override val composer: ComposerViewModel = createComposerViewModel(
        ownerId = ComposerOwnerId("session-draft"),
        dependencies = object : ComposerDependencies {
            override val runtime = object : ComposerRuntimePort {
                override val running = MutableStateFlow(false)
                override val controlsSnapshot = MutableStateFlow(ControlsSnapshot(0L, emptyList()))
                override val turnErrors = emptyFlow<TurnError>()
            }
            override val submit = ComposerSubmitPort { _, _ ->
                error("A draft must be submitted through its New Session owner.")
            }
            override val requestInput = object : ComposerRequestInputPort {
                override val presentation = MutableStateFlow<ComposerRequestInputPresentation>(
                    ComposerRequestInputPresentation.None,
                )
            }
            override val failures = ComposerFailureReporter { _, _ -> }
        },
        ownerScope = composerScope,
    )
    private var closed = false

    init {
        owner.invokeOnCompletion { close() }
        composerScope.launch {
            combine(environments, global.settings.projectState { it.newSession }) { environments, defaults ->
                environments.onlineIds() to defaults
            }.distinctUntilChanged().collectLatest { (online, defaults) ->
                resolveHome(reconcileEnvironment(online, defaults))
            }
        }
    }

    private fun reconcileEnvironment(online: List<String>, defaults: KodexNewSessionSettings): DraftLocation {
        while (true) {
            val before = location.value
            val environmentId = when {
                !before.environmentEdited -> defaultEnvironment(defaults, online)
                providerFor(defaults, before).let { (it as? DraftProviderSelection.Selected)?.configuration is AgentProviderConfig.Acp } ->
                    before.environmentId
                else -> chooseEnvironment(online, before.lastEnvironmentId)
            }
            if (environmentId == before.environmentId) return before
            val next = before.next(environmentId, defaultPath(environmentId))
                .copy(providerOverride = if (before.environmentEdited || before.providerOverride != null) {
                    before.providerAfterMove(defaults, environmentId)
                } else null)
            if (location.compareAndSet(before, next)) return next
        }
    }

    private fun defaultEnvironment(defaults: KodexNewSessionSettings, online: List<String>): String =
        defaults.defaultEnvironmentId ?: chooseEnvironment(online, preferredEnvironmentId)

    private fun providerFor(defaults: KodexNewSessionSettings, location: DraftLocation): DraftProviderSelection =
        location.providerOverride ?: when (val provider = defaults.providerConfig) {
            is AgentProviderSelection.Responses -> DraftProviderSelection.Selected(provider)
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
        return copy(environmentId = environmentId, path = path, revision = revision + 1,
            lastEnvironmentId = environmentId.ifEmpty { lastEnvironmentId })
    }

    private fun checkOpen() {
        check(!closed) { "The draft is closed." }
        owner.ensureActive()
    }

    actual override suspend fun <F> editDefaults(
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

    actual override suspend fun <F> editResponses(
        select: (AgentProviderSelection.Responses) -> F,
        replace: (AgentProviderSelection.Responses) -> AgentProviderSelection.Responses,
    ) {
        checkOpen()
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
                    it.copy(providerOverride = DraftProviderSelection.Selected(replacement), environmentEdited = true)
                }
            }
        }
    }

    actual override fun selectProvider(expectedCwd: AgentCwd?, configuration: AgentProviderConfig) {
        checkOpen()
        val selection: AgentProviderSelection = when (configuration) {
            is AgentProviderConfig.Acp -> configuration
            is AgentProviderConfig.Responses -> configuration.toSelection()
        }
        location.update {
            check(it.cwd == expectedCwd) { "The workspace changed. Select a provider again." }
            // An explicit choice pins the current location, rather than following new global defaults.
            it.copy(providerOverride = DraftProviderSelection.Selected(selection), environmentEdited = true)
        }
    }

    actual override fun updateWorkingDirectory(path: String) {
        checkOpen()
        location.update { it.next(it.environmentId, path) }
    }

    actual override fun updateEnvironmentAndDirectory(environmentId: String, path: String) {
        checkOpen()
        val normalized = environmentId.trim()
        if (normalized !in environments.value.onlineIds()) return
        location.update { current ->
            current.next(normalized, path).copy(environmentEdited = true,
                providerOverride = current.providerAfterMove(global.settings.value.newSession, normalized))
        }
    }

    actual override suspend fun selectEnvironment(environmentId: String) {
        checkOpen()
        val normalized = environmentId.trim()
        if (normalized !in environments.value.onlineIds()) return
        val previous = location.value
        if (previous.environmentId == normalized) return
        val next = previous.next(normalized, "~").copy(environmentEdited = true,
            providerOverride = previous.providerAfterMove(global.settings.value.newSession, normalized))
        if (location.compareAndSet(previous, next)) resolveHome(next)
    }

    private suspend fun resolveHome(expected: DraftLocation) {
        if (expected.environmentId.isBlank() || expected.path != "~") return
        val validated = try {
            views.validateDirectory(
                DirectoryQuery(path = "~", launchBaseDirectory = "", environmentId = expected.environmentId),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!closed && owner.isActive && location.value == expected) {
                views.reportDraftFailure(
                    IllegalStateException("Could not resolve '~' in environment ${expected.environmentId}: ${failure.frontendDiagnostic()}", failure),
                )
            }
            return
        }
        if (validated is DirectoryValidationResult.Failure && !closed && owner.isActive && location.value == expected) {
            views.reportDraftFailure(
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

    actual override suspend fun <T> submit(
        expectedRevision: Long,
        canUseAcp: (AgentCwd, AgentProviderConfig.Acp) -> Boolean,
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
                captured.revision != expectedRevision || captured.text.length == 0
            ) return null
            val capturedLocation = location.value
            val cwd = capturedLocation.cwd ?: return null
            if (cwd.environmentId !in environments.value.onlineIds()) return null
            val defaults = global.settings.value.newSession
            val provider = (providerFor(defaults, capturedLocation) as? DraftProviderSelection.Selected)?.configuration ?: return null
            if (provider is AgentProviderConfig.Acp && !canUseAcp(cwd, provider)) return null
            val index = views.spawnSession(SessionSpawnRequest(
                cwd = cwd,
                providerConfig = when (provider) {
                    is AgentProviderConfig.Acp -> provider
                    is AgentProviderSelection.Responses -> provider.takeIf { capturedLocation.providerOverride != null }
                },
            ))
            checkOpen()
            val persisted = open(index)
            checkOpen()
            val view = views.open(index)
            val binding = view.current()
            binding.submit(listOf(ContentItem.InputText(captured.text)))
            currentCoroutineContext().ensureActive()
            checkOpen()
            composer.clear(captured.revision)
            // Compare revisions: A -> B -> A is still a later user edit.
            val current = location.value
            if (provider is AgentProviderSelection.Responses && current.revision == capturedLocation.revision) {
                val next = current.next(current.environmentId, defaultPath(current.environmentId))
                if (location.compareAndSet(current, next)) composerScope.launch { resolveHome(next) }
            }
            return persisted
        } finally {
            submission.unlock()
        }
    }


    actual override fun close() {
        closed = true
        composer.close()
        composerScope.cancel()
    }
}

private fun List<EnvironmentDescriptor>.onlineIds(): List<String> =
    filter { it.status == EnvironmentStatus.Online }.map { it.environmentId.value }

private fun chooseEnvironment(online: List<String>, preferred: String): String =
    preferred.takeIf { it in online } ?: online.firstOrNull().orEmpty()
