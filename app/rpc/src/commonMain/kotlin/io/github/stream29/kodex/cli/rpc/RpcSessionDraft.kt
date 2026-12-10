@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.agent.contract.ComposerDependencies
import io.github.stream29.kodex.app.agent.contract.ComposerFailureReporter
import io.github.stream29.kodex.app.agent.contract.ComposerLifecycle
import io.github.stream29.kodex.app.agent.contract.ComposerOwnerId
import io.github.stream29.kodex.app.agent.contract.ComposerRequestInputPort
import io.github.stream29.kodex.app.agent.contract.ComposerRequestInputPresentation
import io.github.stream29.kodex.app.agent.contract.ComposerRuntimePort
import io.github.stream29.kodex.app.agent.contract.ComposerSubmitPort
import io.github.stream29.kodex.app.agent.contract.ComposerViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionWorkspace
import io.github.stream29.kodex.app.session.contract.NewSessionDraftSettings
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget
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
import kotlinx.coroutines.flow.map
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
    private val seedTarget = defaultTarget(global.settings.value.newSession, global.environments.value.onlineIds())
    private val seedEnvironmentId = seedTarget.environmentId
    private val submission = Mutex()
    private val responsesOverride = MutableStateFlow<AgentProviderSelection.Responses?>(null)
    private data class DraftLocation(
        val target: WorkspaceTarget,
        val path: String,
        val revision: Long,
        val lastEnvironmentId: String,
        val targetEdited: Boolean = false,
    ) {
        val environmentId: String get() = target.environmentId
    }
    private val location = MutableStateFlow(
        DraftLocation(seedTarget, defaultPath(seedEnvironmentId), 0,
            seedEnvironmentId.ifEmpty { preferredEnvironmentId }),
    )
    private val owner = SupervisorJob(requireNotNull(ownerScope.coroutineContext[Job]) {
        "A draft requires an explicit coroutine owner."
    })
    private val composerScope = CoroutineScope(ownerScope.coroutineContext + owner)
    actual override val providerCatalog: StateFlow<List<ProviderCatalogEntry>> = global.providerCatalogs
    actual override val environmentId: StateFlow<String> = location.projectState { it.environmentId }
    actual override val workspace: StateFlow<NewSessionWorkspace> = location.projectState {
        NewSessionWorkspace(it.target, it.path)
    }
    actual override val environments: StateFlow<List<EnvironmentDescriptor>> = global.environments
    actual override val settings: StateFlow<NewSessionDraftSettings> =
        combine(global.settings.projectState { it.newSession }, location, responsesOverride) { defaults, loc, _ -> project(defaults, loc) }
            .stateIn(composerScope, SharingStarted.Eagerly, project(global.settings.value.newSession, location.value))

    private fun project(defaults: KodexNewSessionSettings, loc: DraftLocation): NewSessionDraftSettings =
        NewSessionDraftSettings(
            // The draft's workspace projection owns incomplete input; AgentCwd is always valid.
            cwd = AgentCwd(loc.environmentId.ifBlank { "unresolved" }, loc.path.ifBlank { "~" }),
            providerConfig = providerFor(defaults, loc.target),
            requestUserInputMode = defaults.requestUserInputMode,
        )

    actual override val composer: ComposerViewModel = createComposerViewModel(
        ownerId = ComposerOwnerId("session-draft"),
        dependencies = object : ComposerDependencies {
            override val runtime = object : ComposerRuntimePort {
                override val running = MutableStateFlow(false)
                override val pendingSteer = MutableStateFlow(emptyList<io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit.Steerable>())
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
            val target = if (!before.targetEdited) defaultTarget(defaults, online) else when (before.target) {
                is WorkspaceTarget.AcpClient -> before.target
                is WorkspaceTarget.BuiltIn -> WorkspaceTarget.BuiltIn(chooseEnvironment(online, before.lastEnvironmentId))
            }
            if (target == before.target) return before
            val next = before.next(target, if (before.environmentId == target.environmentId) before.path else defaultPath(target.environmentId))
            if (location.compareAndSet(before, next)) return next
        }
    }

    private fun defaultTarget(defaults: KodexNewSessionSettings, online: List<String>): WorkspaceTarget {
        val configured = defaults.defaultEnvironmentId
        val id = configured ?: chooseEnvironment(online, preferredEnvironmentId)
        val acp = defaults.providerConfig as? AgentProviderConfig.Acp
        return if (acp != null && configured == id) WorkspaceTarget.AcpClient(acp.clientConfigId, id)
        else WorkspaceTarget.BuiltIn(id)
    }

    private fun providerFor(defaults: KodexNewSessionSettings, target: WorkspaceTarget): AgentProviderSelection =
        when (target) {
            is WorkspaceTarget.BuiltIn -> responsesOverride.value ?: defaults.providerConfig as? AgentProviderSelection.Responses
                ?: KodexNewSessionSettings().providerConfig
            is WorkspaceTarget.AcpClient -> (defaults.providerConfig as? AgentProviderConfig.Acp)
                ?.takeIf { it.clientConfigId == target.clientConfigId && defaults.defaultEnvironmentId == target.environmentId }
                ?: AgentProviderConfig.Acp(target.clientConfigId)
        }

    private fun defaultPath(environmentId: String): String = when {
        environmentId.isEmpty() -> ""
        environmentId == seedEnvironmentId && initialWorkingDirectory.isNotBlank() &&
            (preferredEnvironmentId.isBlank() || environmentId == preferredEnvironmentId) -> initialWorkingDirectory
        else -> "~"
    }

    private fun DraftLocation.next(target: WorkspaceTarget, path: String): DraftLocation {
        check(revision < Long.MAX_VALUE) { "Working directory revisions exhausted." }
        return DraftLocation(target, path, revision + 1, target.environmentId.ifEmpty { lastEnvironmentId }, targetEdited)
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
        if (global.settings.value.newSession.providerConfig is AgentProviderConfig.Acp) {
            check(location.value.target is WorkspaceTarget.BuiltIn) { "Select a Responses target first." }
            responsesOverride.update { replace(it ?: KodexNewSessionSettings().providerConfig as AgentProviderSelection.Responses) }
        } else {
            super<NewSessionDraftPort>.editResponses(select, replace)
        }
    }

    actual override fun updateWorkingDirectory(path: String) {
        checkOpen()
        location.update { it.next(it.target, path) }
    }

    actual override fun updateEnvironmentAndDirectory(environmentId: String, path: String) {
        checkOpen()
        val normalized = environmentId.trim()
        if (normalized !in environments.value.onlineIds()) return
        location.update { it.next(WorkspaceTarget.BuiltIn(normalized), path).copy(targetEdited = true) }
    }

    actual override suspend fun selectEnvironment(environmentId: String) {
        val normalized = environmentId.trim()
        if (normalized !in environments.value.onlineIds()) return
        selectWorkspace(WorkspaceTarget.BuiltIn(normalized), null)
    }

    actual override suspend fun selectWorkspace(target: WorkspaceTarget, directory: String?) {
        checkOpen()
        if (target is WorkspaceTarget.AcpClient) check(target.environmentId in environments.value.onlineIds()) {
            "The selected environment is not online."
        }
        val previous = location.value
        val path = directory ?: if (previous.environmentId == target.environmentId) previous.path else "~"
        if (previous.target == target && previous.path == path) return
        val next = previous.next(target, path).copy(targetEdited = true)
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
        } catch (_: Exception) {
            null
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

    actual override suspend fun <T> submit(expectedRevision: Long, open: suspend (AgentId) -> T): T? =
        submitCaptured(expectedRevision, null, open)

    actual override suspend fun <T> submitAcp(
        expectedRevision: Long,
        clientConfigId: String,
        configOverrides: Map<String, String>,
        open: suspend (AgentId) -> T,
    ): T? = submitCaptured(expectedRevision, AgentProviderConfig.Acp(clientConfigId, configOverrides), open)

    private suspend fun <T> submitCaptured(
        expectedRevision: Long,
        acp: AgentProviderConfig.Acp?,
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
            val targetMatches = when (val target = capturedLocation.target) {
                is WorkspaceTarget.BuiltIn -> acp == null
                is WorkspaceTarget.AcpClient -> acp?.clientConfigId == target.clientConfigId
            }
            if (!targetMatches || capturedLocation.environmentId !in environments.value.onlineIds() ||
                capturedLocation.path.isBlank()) return null
            val defaults = global.settings.value.newSession
            val provider = acp ?: providerFor(defaults, capturedLocation.target)
            val index = views.spawnSession(SessionSpawnRequest(
                cwd = AgentCwd(capturedLocation.environmentId, capturedLocation.path),
                providerConfig = provider.takeUnless { it == defaults.providerConfig },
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
            if (acp == null && current.revision == capturedLocation.revision) {
                val next = current.next(current.target, defaultPath(current.environmentId))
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
