package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.agent.contract.AgentSettingsViewModel
import io.github.stream29.kodex.app.agent.contract.ExecutionSettingsEditor
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
import io.github.stream29.kodex.app.application.contract.AgentPageActionTarget
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.application.contract.ApplicationTab
import io.github.stream29.kodex.app.application.contract.SubagentTabAncestry
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationSessionCatalog
import io.github.stream29.kodex.app.application.contract.FrontendToastHost
import io.github.stream29.kodex.app.application.contract.FrontendToastSeverity
import io.github.stream29.kodex.app.application.contract.SubagentsCatalogPort
import io.github.stream29.kodex.app.application.contract.WorkspaceFilesLocation
import io.github.stream29.kodex.app.application.contract.WorkspaceFilesPort
import io.github.stream29.kodex.app.application.contract.WorkspaceFilesViewModelImpl
import io.github.stream29.kodex.app.application.contract.WorkspacePreviewViewModel
import io.github.stream29.kodex.app.application.contract.WorkspacePreviewViewModelImpl
import io.github.stream29.kodex.app.sessiondelete.createSessionDeleteViewModel
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteDependencies
import io.github.stream29.kodex.app.sessionrename.createSessionRenameViewModel
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameDependencies
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.application.contract.RenameSessionPopupViewModel
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.app.schedules.createSchedulesCatalogViewModel
import io.github.stream29.kodex.app.workingdirectory.createWorkspaceDirectoryViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelFactory
import io.github.stream29.kodex.app.session.contract.AgentParentAnchor
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModelRegistry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupActions
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.canDeleteSession
import io.github.stream29.kodex.app.sessioncatalog.contract.createSessionGroupsViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.createTasksCatalogViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.settings.contract.SettingsViewModelArguments
import io.github.stream29.kodex.app.settings.contract.SettingsViewModelFactory
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

public actual fun createApplicationViewModel(
    sessions: PersistedSessionViewModelRegistry,
    newSessionFactory: NewSessionViewModelFactory,
    settingsFactory: SettingsViewModelFactory,
    loginFactory: OpenAiLoginViewModelFactory,
    createDirectoryPicker: (String) -> DirectoryPickerViewModel,
    newSessionArguments: NewSessionViewModelArguments,
    ownerScope: CoroutineScope,
    sessionGroups: ApplicationSessionCatalog?,
    schedules: SchedulesCatalogPort?,
    subagents: SubagentsCatalogPort?,
    turnErrors: (AgentTabViewModel) -> Flow<TurnError>,
    toastHost: FrontendToastHost?,
    workspaceFilesPort: WorkspaceFilesPort?,
): ApplicationViewModel = ApplicationViewModelImpl(
    sessions, newSessionFactory,
    settingsFactory, loginFactory, { path, _ -> createDirectoryPicker(path) }, newSessionArguments,
    ownerScope, sessionGroups, schedules, subagents, turnErrors, toastHost, workspaceFilesPort,
)

public actual fun createApplicationViewModel(
    sessions: PersistedSessionViewModelRegistry,
    newSessionFactory: NewSessionViewModelFactory,
    settingsFactory: SettingsViewModelFactory,
    loginFactory: OpenAiLoginViewModelFactory,
    createDirectoryPicker: (initialDirectory: String, environmentId: String) -> DirectoryPickerViewModel,
    newSessionArguments: NewSessionViewModelArguments,
    ownerScope: CoroutineScope,
    sessionGroups: ApplicationSessionCatalog?,
    schedules: SchedulesCatalogPort?,
    subagents: SubagentsCatalogPort?,
    turnErrors: (AgentTabViewModel) -> Flow<TurnError>,
    toastHost: FrontendToastHost?,
    workspaceFilesPort: WorkspaceFilesPort?,
): ApplicationViewModel = ApplicationViewModelImpl(
    sessions, newSessionFactory,
    settingsFactory, loginFactory, createDirectoryPicker, newSessionArguments,
    ownerScope, sessionGroups, schedules, subagents, turnErrors, toastHost, workspaceFilesPort,
)

/**
 * Owns only application navigation, popup identity, and child lifetimes.
 *
 * Navigation mutations are serialized. Submission additionally has nonqueueing
 * admission and an Application-owned lifetime. Child work may suspend while the
 * command lock is held so later commands cannot reinterpret a captured target.
 */
internal class ApplicationViewModelImpl(
    private val sessions: PersistedSessionViewModelRegistry,
    newSessionFactory: NewSessionViewModelFactory,
    private val settingsFactory: SettingsViewModelFactory,
    private val loginFactory: OpenAiLoginViewModelFactory,
    private val createDirectoryPicker: (String, String) -> DirectoryPickerViewModel,
    newSessionArguments: NewSessionViewModelArguments,
    ownerScope: CoroutineScope,
    private val sessionGroups: ApplicationSessionCatalog? = null,
    private val schedules: SchedulesCatalogPort? = null,
    subagents: SubagentsCatalogPort? = null,
    private val turnErrors: (AgentTabViewModel) -> Flow<TurnError> = { emptyFlow() },
    toastHost: FrontendToastHost? = null,
    workspaceFilesPort: WorkspaceFilesPort? = null,
) : ApplicationViewModel {
    constructor(
        sessions: PersistedSessionViewModelRegistry,
        newSessionFactory: NewSessionViewModelFactory,
        settingsFactory: SettingsViewModelFactory,
        loginFactory: OpenAiLoginViewModelFactory,
        createDirectoryPicker: (String) -> DirectoryPickerViewModel,
        newSessionArguments: NewSessionViewModelArguments,
        ownerScope: CoroutineScope,
        sessionGroups: ApplicationSessionCatalog? = null,
    ) : this(
        sessions, newSessionFactory, settingsFactory, loginFactory,
        { path, _ -> createDirectoryPicker(path) },
        newSessionArguments, ownerScope, sessionGroups,
    )
    private val commandMutex = Mutex()
    private val relatedAgentMutex = Mutex()
    private val submissionGate = MutableStateFlow(false)
    override val newSessionSubmitting: StateFlow<Boolean> = submissionGate.asStateFlow()
    private val parent = requireNotNull(ownerScope.coroutineContext[Job]) {
        "Application commands require a frontend owner."
    }
    override val newSession: NewSessionViewModel = newSessionFactory.create(newSessionArguments)
    private val commandOwner = SupervisorJob(parent)
    private val commands = CoroutineScope(ownerScope.coroutineContext + commandOwner)
    private val closed = MutableStateFlow(false)
    override val toastHost: FrontendToastHost = toastHost ?: FrontendToastHost(commands)
    override val workspaceFiles = workspaceFilesPort?.let { WorkspaceFilesViewModelImpl(commands, it) }
    override val workspacePreview: WorkspacePreviewViewModel? =
        workspaceFilesPort?.let { WorkspacePreviewViewModelImpl(commands, it) }
    // Mutated under commandMutex. Tab selection never controls the error feed lifetime.
    private val errorObservers = mutableMapOf<AgentId, Pair<AgentTabViewModel, Job>>()
    private val catalogActions = object : SessionGroupActions {
        override suspend fun open(row: SessionCatalogRow) {
            commandMutex.withLock {
                ensureOpen()
                val tab = sessionGroups?.open(
                    row.rootAgentId, row.name, row.environmentId,
                    row.lifecycle, row.hasError,
                ) ?: sessions.open(row.rootAgentId)
                ensureOpen()
                selectOpened(tab)
            }
        }

        override suspend fun rename(row: SessionCatalogRow) {
            commandMutex.withLock {
                ensureOpen()
                val rootAgentId = row.rootAgentId
                val tab = navigation.value.builtInTabs.filterIsInstance<PersistedSessionViewModel>()
                    .firstOrNull { it.agentId == rootAgentId }
                lateinit var popup: ApplicationPopupState.RenameSession
                val child = createSessionRenameViewModel(row.name.orEmpty(), SessionRenameDependencies { name ->
                    commandMutex.withLock {
                        ensureOpen()
                        if (mutablePopup.value !== popup) throw CancellationException("Rename is no longer current.")
                        sessionGroups?.rename(rootAgentId, name) ?: checkNotNull(tab).rename(name)
                    }
                })
                popup = ApplicationPopupState.RenameSession(object : RenameSessionPopupViewModel, SessionRenameViewModel by child {
                    override val target = tab
                })
                installPopup(popup)
            }
        }

        override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) {
            commandMutex.withLock {
                ensureOpen()
                if (archived) sessions.archiveSession(rootAgentId) else sessions.unarchiveSession(rootAgentId)
            }
        }

        override suspend fun requestDelete(row: SessionCatalogRow) {
            commandMutex.withLock {
                ensureOpen()
                if (!canDeleteSession(row.running) || !canDeleteOpenRoot(row.rootAgentId)) return@withLock
                installDeleteSessionPopup(row.rootAgentId, row.name) { id ->
                    deleteSessionLocked(id)
                }
            }
        }

        override suspend fun requestNewSession(environmentId: String?, cwd: String?) = openNewSession(environmentId, cwd)
    }
    private val lazyCatalog = lazy { sessionGroups?.takeUnless { closed.value }?.let {
        createSessionGroupsViewModel(commands, it, catalogActions)
    } }
    private val lazyTasks = lazy { sessionGroups?.takeUnless { closed.value }?.let {
        createTasksCatalogViewModel(commands, it, catalogActions)
    } }
    override val sessionCatalog: SessionGroupsViewModel? get() = lazyCatalog.value
    override val tasksCatalog get() = lazyTasks.value
    private val lazySchedules = lazy {
        schedules?.takeUnless { closed.value }?.let { port ->
            createSchedulesCatalogViewModel(commands, port, catalogActions)
        }
    }
    override val schedulesCatalog get() = lazySchedules.value

    private val mutableNavigation = MutableStateFlow(
        ApplicationNavigationState(
            tabs = emptyList(),
            selection = ApplicationTabSelection.NewSession,
        ),
    )
    private val mutablePopup =
        MutableStateFlow<ApplicationPopupState>(ApplicationPopupState.Closed)
    private var workingDirectoryOwner: Pair<ApplicationPopupState.WorkingDirectory, AgentTabViewModel>? = null

    override val navigation: StateFlow<ApplicationNavigationState> =
        mutableNavigation.asStateFlow()
    override val popup: StateFlow<ApplicationPopupState> = mutablePopup.asStateFlow()
    override val subagentsSidebar = subagents?.let {
        SubagentsSidebarViewModelImpl(commands, it, { navigation.value.selectedTab }, { target, outcome ->
            commandMutex.withLock {
                ensureOpen()
                if (outcome == null) sessions.reopenAgent(target) else sessions.completeAgent(target, outcome)
            }
        }, navigate = { source, target, relation, valid ->
            navigateFromAgent(target, relation) {
                !closed.value && navigation.value.selectedTab === source && valid()
            } != null
        })
    }

    init {
        commandOwner.invokeOnCompletion { closeOwnedResources() }
        workspaceFiles?.let { files ->
            commands.launch {
                newSession.environments.collect { inventory ->
                    val location = files.state.value.location ?: return@collect
                    val name = inventory.firstOrNull { it.environmentId.value == location.environmentId }?.displayName
                    files.selectLocation(location.copy(environmentName = name))
                }
            }
        }
    }

    override suspend fun openSession(rootAgentId: AgentId): PersistedSessionViewModel =
        commandMutex.withLock {
            ensureOpen()
            val opened = sessions.open(rootAgentId)
            ensureOpen()
            selectOpened(opened)
            opened
        }

    override suspend fun openAgent(agentId: AgentId): AgentTabViewModel {
        val waiter = currentCoroutineContext()
        waiter.ensureActive()
        // Keep ownership of the in-flight local handle even if the renderer cancels
        // its wait. A cancelled caller cannot select the result.
        return commands.async {
            commandMutex.withLock {
                ensureOpen()
                waiter.ensureActive()
                val existing = mutableNavigation.value.builtInTabs.firstOrNull { it.agentId == agentId }
                val opened = existing ?: sessions.openAgent(agentId)
                try {
                    ensureOpen()
                    waiter.ensureActive()
                    selectOpened(opened)
                    opened
                } catch (failure: Throwable) {
                    if (existing == null) withContext(NonCancellable) { sessions.releaseAgent(opened) }
                    throw failure
                }
            }
        }.await()
    }

    private fun selectOpened(opened: AgentTabViewModel, relation: Pair<AgentId, AgentId>? = null): ApplicationNavigationState {
        val current = mutableNavigation.value
        val index = current.tabs.indexOfFirst { it is ApplicationTab.BuiltInAgent && it.tab.agentId == opened.agentId }
        check(index < 0 || (current.tabs[index] as ApplicationTab.BuiltInAgent).tab === opened) {
            "Registry changed the open handle for Agent ${opened.agentId}."
        }
        observeTurnErrors(opened)
        val parent = (opened as? SubagentTabAncestry)?.parentAgentId
        val effectiveRelation = parent?.let { opened.agentId to it } ?: relation
        val next = current.copy(
            tabs = if (index < 0) current.tabs + ApplicationTab.BuiltInAgent(opened) else current.tabs,
            selection = ApplicationTabSelection.SelectedTab(if (index < 0) current.tabs.size else index),
            parentAgentIds = if (effectiveRelation == null) current.parentAgentIds else current.parentAgentIds + effectiveRelation,
        )
        publishNavigation(next)
        return mutableNavigation.value
    }

    private fun observeTurnErrors(tab: AgentTabViewModel) {
        val previous = errorObservers[tab.agentId]
        if (previous?.first === tab) return
        previous?.second?.cancel()
        val observer = commands.launch(start = CoroutineStart.UNDISPATCHED) {
            turnErrors(tab).collect { error ->
                ensureActive()
                if (!closed.value) toastHost.show(
                    "Agent #${tab.agentId.value}: ${error.kind} (${error.code}), command ${error.commandId}\n${error.message}",
                    FrontendToastSeverity.Error,
                    key = "turn-error:${tab.agentId.value}:${error.commandId}:${error.kind}:${error.code}",
                )
            }
        }
        errorObservers[tab.agentId] = tab to observer
    }

    private fun stopObservingTurnErrors(tab: AgentTabViewModel) {
        val observer = errorObservers[tab.agentId]
        if (observer?.first !== tab) return
        errorObservers.remove(tab.agentId)
        observer.second.cancel()
    }

    internal fun publishNavigation(next: ApplicationNavigationState) {
        val previous = mutableNavigation.value
        mutableNavigation.value = next
        syncTabActivation(previous, next)
        subagentsSidebar?.selectionChanged()
    }

    private fun syncTabActivation(previous: ApplicationNavigationState, next: ApplicationNavigationState) {
        val previousSelected = previous.selectedTab
        val nextSelected = next.selectedTab
        val previousTabs = previous.builtInTabs
        val nextTabs = next.builtInTabs
        if (previousSelected != null && previousSelected !== nextSelected) {
            previousSelected.setActive(false)
        }
        for (tab in nextTabs) {
            if (tab !== nextSelected && tab !== previousSelected && previousTabs.none { it === tab }) {
                tab.setActive(false)
            }
        }
        if (nextSelected != null && (nextSelected !== previousSelected || previousTabs.none { it === nextSelected })) {
            nextSelected.setActive(true)
        }
    }

    private fun isValidChildAncestry(parentId: AgentId, childAgentId: AgentId): Boolean {
        if (parentId == childAgentId) return false
        val parents = navigation.value.parentAgentIds
        val knownParent = parents[childAgentId]
        if (knownParent != null && knownParent != parentId) return false
        var ancestor = parents[parentId]
        val visited = mutableSetOf<AgentId>()
        while (ancestor != null && visited.add(ancestor)) {
            if (ancestor == childAgentId) return false
            ancestor = parents[ancestor]
        }
        return true
    }

    override suspend fun enterChild(
        source: AgentPageActionTarget, index: Int, generation: Long, revision: Long, childAgentId: AgentId,
    ): Unit = enterChild(source, index, generation, revision, childAgentId, ordinal = null)

    override suspend fun enterChild(
        source: AgentPageActionTarget, index: Int, generation: Long, revision: Long, childAgentId: AgentId,
        ordinal: Int?,
    ) {
        if (source.tab.agentId == childAgentId) return
        fun matchesRow(): Boolean {
            if (!isValidChildAncestry(source.tab.agentId, childAgentId)) return false
            val history = source.agent.historyIndex
            val window = history.window.value
            val matched = if (ordinal != null) {
                window.entryAtOrNull(index, ordinal)?.createdChildAgentId == childAgentId
            } else {
                window.entriesAt(index).any { it.createdChildAgentId == childAgentId }
            }
            return window.revision == revision && history.contains(generation, index) && matched
        }
        navigateFromAgent(childAgentId, childAgentId to source.tab.agentId) { isCurrentPage(source) && matchesRow() }
    }

    override suspend fun enterChildFromHistory(
        source: AgentPageActionTarget,
        generation: Long,
        rowKey: HistoryRowKey,
        childAgentId: AgentId,
    ) {
        if (source.tab.agentId == childAgentId) return
        fun matchesHistoryRow(): Boolean =
            isValidChildAncestry(source.tab.agentId, childAgentId) &&
                source.agent.history.containsSubagent(generation, rowKey, childAgentId)
        navigateFromAgent(childAgentId, childAgentId to source.tab.agentId) {
            isCurrentPage(source) && matchesHistoryRow()
        }
    }

    private suspend fun selectParent(source: AgentPageActionTarget): ApplicationNavigationState? {
        val parentId = navigation.value.parentAgentIds[source.tab.agentId] ?: return null
        return navigateFromAgent(parentId, relation = null) {
            isCurrentPage(source) && navigation.value.parentAgentIds[source.tab.agentId] == parentId
        }
    }

    override suspend fun returnToParent(source: AgentPageActionTarget) {
        selectParent(source)
    }

    override suspend fun returnToParent(source: AgentPageActionTarget, anchor: AgentParentAnchor) {
        val selected = selectParent(source) ?: return
        val parent = requireNotNull(selected.selectedTab)
        val binding = parent.agent.value ?: return
        parent.locateChildEvent(binding, source.tab.agentId, anchor) {
            navigation.value === selected && source.tab.agent.value === source.agent &&
                source.agent.lifecycle.value == AgentLifecycleState.Open && parent.agent.value === binding
        }
    }

    /**
     * Resolve outside the command lock: a slow activation must not block selection or close.
     * Publish only against the original navigation snapshot, including an away-and-back switch.
     */
    private suspend fun navigateFromAgent(
        agentId: AgentId,
        relation: Pair<AgentId, AgentId>?,
        valid: () -> Boolean,
    ): ApplicationNavigationState? {
        val snapshot = navigation.value
        val waiter = currentCoroutineContext()
        fun isCurrent() = waiter.isActive && navigation.value === snapshot && valid()
        return commands.async {
            relatedAgentMutex.withLock related@{
                if (!isCurrent()) return@related null
                var opened: AgentTabViewModel? = null
                var retained = false
                try {
                    val target = snapshot.builtInTabs.firstOrNull { it.agentId == agentId }
                        ?: sessions.openAgent(agentId).also { opened = it }
                    if (!isCurrent()) return@related null
                    commandMutex.withLock publish@{
                        if (!isCurrent()) return@publish null
                        currentCoroutineContext().ensureActive()
                        selectOpened(target, relation).also { retained = true }
                    }
                } finally {
                    val unused = opened
                    if (!retained && unused != null) withContext(NonCancellable) {
                        commandMutex.withLock {
                            if (navigation.value.builtInTabs.none { it === unused }) sessions.releaseAgent(unused)
                        }
                    }
                }
            }
        }.await()
    }

    override suspend fun selectTab(target: AgentTabViewModel): Boolean =
        selectTabMatching { it is ApplicationTab.BuiltInAgent && it.tab === target }

    private suspend fun selectTabMatching(matches: (ApplicationTab) -> Boolean): Boolean = commandMutex.withLock {
        ensureOpen()
        val current = mutableNavigation.value
        val index = current.tabs.indexOfFirst(matches)
        if (index < 0) return@withLock false
        if (current.selection != ApplicationTabSelection.SelectedTab(index)) {
            publishNavigation(current.copy(selection = ApplicationTabSelection.SelectedTab(index)))
        }
        true
    }

    override suspend fun openNewSession(environmentId: String?, cwd: String?): Unit = commandMutex.withLock {
        ensureOpen()
        if (environmentId != null && cwd != null) newSession.updateEnvironmentAndDirectory(environmentId, cwd)
        else if (environmentId != null) newSession.selectEnvironment(environmentId)
        else if (cwd != null) newSession.updateWorkingDirectory(cwd)
        newSession.refreshAcpClients()
        publishNavigation(mutableNavigation.value.copy(selection = ApplicationTabSelection.NewSession))
    }

    override suspend fun closeTab(target: AgentTabViewModel): Boolean = commandMutex.withLock {
        ensureOpen()
        closeTabLocked(target)
    }

    override suspend fun archiveSession(
        target: PersistedSessionViewModel,
        closeTab: Boolean,
    ): Boolean = commandMutex.withLock {
        ensureOpen()
        if (mutableNavigation.value.builtInTabs.none { child -> child === target }) {
            return@withLock false
        }
        sessions.archiveSession(target.rootAgentId)
        if (closeTab) {
            check(closeTabLocked(target)) {
                "Session tab disappeared during a serialized archive-and-close command."
            }
        }
        true
    }

    override suspend fun unarchiveSession(target: PersistedSessionViewModel): Boolean = commandMutex.withLock {
        ensureOpen()
        if (navigation.value.builtInTabs.none { it === target }) return@withLock false
        sessions.unarchiveSession(target.rootAgentId)
        true
    }

    override suspend fun completeAgent(
        target: AgentTabViewModel,
        outcome: AgentCompletionOutcome,
    ): Boolean = commandMutex.withLock {
        ensureOpen()
        if (target is PersistedSessionViewModel || navigation.value.builtInTabs.none { it === target }) {
            return@withLock false
        }
        sessions.completeAgent(target.agentId, outcome)
        true
    }

    override suspend fun reopenAgent(target: AgentTabViewModel): Boolean = commandMutex.withLock {
        ensureOpen()
        if (target is PersistedSessionViewModel || navigation.value.builtInTabs.none { it === target }) {
            return@withLock false
        }
        sessions.reopenAgent(target.agentId)
        true
    }

    override suspend fun submitNewSession(expectedRevision: Long): ApplicationTab? {
        ensureOpen()
        currentCoroutineContext().ensureActive()
        if (!submissionGate.compareAndSet(expect = false, update = true)) return null
        // This Deferred belongs to Application, never to the renderer/caller Job.
        // Completion resets admission even if shutdown cancels it before its body starts.
        val accepted = commands.async {
            commandMutex.withLock {
                ensureOpen()
                val input = newSession.composer.state.value
                if (input.revision != expectedRevision || input.text.length == 0) return@withLock null
                var pendingTab: PersistedSessionViewModel? = null
                try {
                    val persisted = newSession.submit(expectedRevision) { id ->
                        sessions.open(id).also {
                            pendingTab = it
                            observeTurnErrors(it)
                        }
                    } ?: return@withLock null
                    currentCoroutineContext().ensureActive()
                    ensureOpen()
                    selectOpened(persisted).selectedApplicationTab
                } finally {
                    pendingTab?.let { pending ->
                        if (navigation.value.builtInTabs.none { it === pending }) stopObservingTurnErrors(pending)
                    }
                }
            }
        }
        accepted.invokeOnCompletion { submissionGate.value = false }
        try {
            return accepted.await()
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) {
                // async failures otherwise disappear once the only waiter unmounts.
                // Only the abandoned path installs a reporter: a live waiter receives
                // the original exception through its existing operation-failure path.
                // This observer is also owned/cancelled/joined by Application.
                commands.launch { accepted.await() }
            }
            throw cancelled
        }
    }

    override suspend fun openSettingsPopup(
        target: PersistedSessionViewModel?,
        initialPage: SettingsPage,
    ): ApplicationPopupState.Settings = commandMutex.withLock {
        ensureOpen()
        if (target != null) requireOwned(target)
        installPopup(
            ApplicationPopupState.Settings(
                target = target,
                viewModel = settingsFactory.create(
                    SettingsViewModelArguments(target, initialPage),
                ),
            ),
        )
    }

    override suspend fun openAgentSettingsPopup(target: AgentPageActionTarget): ApplicationPopupState.Settings? =
        commandMutex.withLock {
            ensureOpen()
            if (!isCurrentPage(target)) return@withLock null
            val session = target.tab as? PersistedSessionViewModel
            installPopup(ApplicationPopupState.Settings(
                target = session,
                owner = target.tab,
                viewModel = settingsFactory.create(SettingsViewModelArguments(
                    session, SettingsPage.CurrentSession, target.agent, { isCurrentPage(target) },
                )),
            ))
        }

    override suspend fun openAgentWorkingDirectoryPopup(target: AgentPageActionTarget): ApplicationPopupState.WorkingDirectory? =
        commandMutex.withLock {
            ensureOpen()
            if (!isCurrentPage(target)) return@withLock null
            val agent = target.agent
            check(agent.coreSync.value == AgentCoreSyncState.Ready) { "The Agent is not synchronized." }
            val initialSnapshot = agent.pendingWorkspace.value ?: agent.settings.value.cwd
            val envId = initialSnapshot.environmentId
            val initialCwd = initialSnapshot.path
            lateinit var created: ApplicationPopupState.WorkingDirectory
            created = ApplicationPopupState.WorkingDirectory(createWorkspaceDirectoryViewModel(
                initialEnvironmentId = envId,
                initialDirectory = initialCwd,
                environments = newSession.environments,
                canChangeEnvironment = true,
                createPicker = createDirectoryPicker,
            ) { chosenEnvId, cwd ->
                check(mutablePopup.value === created && isCurrentPage(target)) {
                    "The working directory changed. Open the picker again."
                }
                updateAgentDirectory(agent, envId, initialCwd, chosenEnvId, cwd)
            })
            workingDirectoryOwner = created to target.tab
            installPopup(created)
        }

    override fun initializeWorkspaceFiles() {
        val files = workspaceFiles ?: return
        if (files.state.value.location != null || !commandOwner.isActive) return
        val agent = navigation.value.selectedTab?.agent?.value ?: return
        val cwd = agent.settings.value.cwd
        val name = workspaceEnvironmentName(cwd.environmentId)
            ?: agent.environment.value?.takeIf { it.environmentId.value == cwd.environmentId }?.displayName
        files.selectLocation(WorkspaceFilesLocation(cwd.environmentId, name, cwd.path))
    }

    override suspend fun openWorkspaceFilesDirectoryPopup(): ApplicationPopupState.WorkingDirectory? =
        commandMutex.withLock {
            ensureOpen()
            val files = workspaceFiles ?: return@withLock null
            initializeWorkspaceFiles()
            val location = files.state.value.location
            val draft = newSession.settings.value.cwd
            val envId = location?.environmentId ?: draft?.environmentId ?: newSession.environmentId.value
            val directory = location?.rootDirectory ?: draft?.path ?: "~"
            lateinit var created: ApplicationPopupState.WorkingDirectory
            created = ApplicationPopupState.WorkingDirectory(createWorkspaceDirectoryViewModel(
                initialEnvironmentId = envId,
                initialDirectory = directory,
                environments = newSession.environments,
                canChangeEnvironment = true,
                createPicker = createDirectoryPicker,
            ) { selectedEnvironment, selectedDirectory ->
                commandMutex.withLock {
                    ensureOpen()
                    check(mutablePopup.value === created) { "The Files directory picker is no longer current." }
                    check(selectedEnvironment.isNotBlank()) { "Select an execution environment to browse Files." }
                    files.selectLocation(WorkspaceFilesLocation(
                        selectedEnvironment, workspaceEnvironmentName(selectedEnvironment), selectedDirectory,
                    ))
                }
            })
            installPopup(created)
        }

    private fun workspaceEnvironmentName(environmentId: String): String? =
        newSession.environments.value.firstOrNull { it.environmentId.value == environmentId }?.displayName

    override suspend fun openRenameSessionPopup(
        target: PersistedSessionViewModel,
    ): ApplicationPopupState.RenameSession = commandMutex.withLock {
        ensureOpen()
        requireOwned(target)
        installPopup(
            ApplicationPopupState.RenameSession(ApplicationSessionRenameAdapter(target)),
        )
    }

    override suspend fun openDeleteSessionPopup(
        rootAgentId: AgentId,
    ): ApplicationPopupState.DeleteSession? = commandMutex.withLock {
        ensureOpen()
        if (!canDeleteOpenRoot(rootAgentId)) return@withLock null
        val target = mutableNavigation.value.builtInTabs
            .filterIsInstance<PersistedSessionViewModel>()
            .firstOrNull { child -> child.rootAgentId == rootAgentId }
        installDeleteSessionPopup(rootAgentId, target?.name?.value) { deleteSessionLocked(rootAgentId) }
    }

    override suspend fun openDeleteSessionPopup(
        target: PersistedSessionViewModel,
    ): ApplicationPopupState.DeleteSession? = commandMutex.withLock {
        ensureOpen()
        if (navigation.value.builtInTabs.none { it === target } || !canDeleteOpenRoot(target.rootAgentId)) return@withLock null
        installDeleteSessionPopup(target.rootAgentId, target.name.value) {
            navigation.value.builtInTabs.any { it === target } && deleteSessionLocked(target.rootAgentId)
        }
    }

    private fun installDeleteSessionPopup(
        rootAgentId: AgentId, name: String?, delete: suspend (AgentId) -> Boolean,
    ): ApplicationPopupState.DeleteSession {
        lateinit var popup: ApplicationPopupState.DeleteSession
        popup = ApplicationPopupState.DeleteSession(createSessionDeleteViewModel(rootAgentId, name, SessionDeleteDependencies {
            commandMutex.withLock {
                ensureOpen()
                if (mutablePopup.value !== popup) return@withLock false
                delete(it)
            }
        }))
        return installPopup(popup)
    }

    override suspend fun openLoginPopup(
        returnTo: ApplicationPopupState.Settings,
        target: io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget,
    ): ApplicationPopupState.Login =
        commandMutex.withLock {
            ensureOpen()
            check(mutablePopup.value === returnTo) {
                "OpenAI Login can only return to the current Settings popup."
            }
            val created = ApplicationPopupState.Login(
                viewModel = loginFactory.create(target),
                returnTo = returnTo,
            )
            mutablePopup.value = created
            created
        }

    override suspend fun openWorkingDirectoryPopup(
        target: ExecutionSettingsEditor,
    ): ApplicationPopupState.WorkingDirectory = commandMutex.withLock {
        ensureOpen()
        val sessionOwner = requireOwned(target)
        val targetAgent = (target as? AgentViewModel) ?: sessionOwner?.agent?.value
        if (target !== newSession && targetAgent != null) {
            check(targetAgent.coreSync.value == AgentCoreSyncState.Ready) { "The Agent is not synchronized." }
        }
        val draftWorkspace = if (target === newSession) newSession.settings.value.cwd else null
        val agentWorkspace = targetAgent?.let { it.pendingWorkspace.value ?: it.settings.value.cwd }
        val envId = when {
            target === newSession -> draftWorkspace?.environmentId ?: newSession.environmentId.value
            agentWorkspace != null -> agentWorkspace.environmentId
            target is AgentSettingsViewModel -> target.settings.value.cwd.environmentId
            else -> ""
        }
        val initialCwd = draftWorkspace?.path ?: agentWorkspace?.path ?: if (target === newSession) {
            "~"
        } else {
            (target as AgentSettingsViewModel).settings.value.cwd.path
        }
        lateinit var created: ApplicationPopupState.WorkingDirectory
        created = ApplicationPopupState.WorkingDirectory(createWorkspaceDirectoryViewModel(
            initialEnvironmentId = envId,
            initialDirectory = initialCwd.ifBlank { "~" },
            environments = newSession.environments,
            canChangeEnvironment = target === newSession || targetAgent != null && newSession.environments.value.isNotEmpty(),
            createPicker = createDirectoryPicker,
        ) { chosenEnvId, cwd ->
            if (target === newSession) {
                commandMutex.withLock {
                    ensureOpen()
                    check(mutablePopup.value === created && newSession.settings.value.cwd == draftWorkspace) {
                        "The workspace changed. Open the picker again."
                    }
                    if (chosenEnvId.isEmpty()) newSession.updateWorkingDirectory(cwd)
                    else newSession.updateEnvironmentAndDirectory(chosenEnvId, cwd)
                }
            } else {
                check(mutablePopup.value === created) { "The working directory changed. Open the picker again." }
                if (targetAgent != null) {
                    check(sessionOwner == null || sessionOwner.agent.value === targetAgent) {
                        "The working directory changed. Open the picker again."
                    }
                    updateAgentDirectory(targetAgent, envId, initialCwd, chosenEnvId, cwd)
                } else target.updateWorkingDirectory(cwd)
            }
        })
        workingDirectoryOwner = sessionOwner?.let { created to it }
        installPopup(created)
    }

    private suspend fun updateAgentDirectory(
        agent: AgentViewModel,
        initialEnvironmentId: String,
        initialDirectory: String,
        chosenEnvironmentId: String,
        directory: String,
    ) {
        check(agent.coreSync.value == AgentCoreSyncState.Ready) { "The Agent is not synchronized." }
        val environmentId = chosenEnvironmentId.ifEmpty { initialEnvironmentId }
        agent.updateWorkspace(initialEnvironmentId, initialDirectory, environmentId, directory)
    }

    override fun dismissPopup(expected: ApplicationPopupState.Open): Boolean {
        val current = mutablePopup.value
        if (current !== expected) return false
        val replacement = when (current) {
            is ApplicationPopupState.Login -> current.returnTo
            else -> ApplicationPopupState.Closed
        }
        if (!mutablePopup.compareAndSet(current, replacement)) return false
        when (current) {
            is ApplicationPopupState.Login -> current.viewModel.close()
            else -> closePopupChild(current)
        }
        if (current is ApplicationPopupState.Settings) newSession.refreshAcpClients()
        return true
    }

    override suspend fun shutdown() {
        closeOwnedResources()
        commandOwner.join()
        commandMutex.withLock { sessions.shutdown() }
    }

    override fun close() {
        closeOwnedResources()
    }

    private suspend fun closeTabLocked(target: AgentTabViewModel): Boolean {
        val current = mutableNavigation.value
        val index = current.tabs.indexOfFirst { it is ApplicationTab.BuiltInAgent && it.tab === target }
        if (index < 0) return false
        closePopupOwnedBy(target)
        val remaining = current.tabs.toMutableList().apply { removeAt(index) }
        publishNavigation(current.afterRemoval(remaining))
        stopObservingTurnErrors(target)
        withContext(NonCancellable) { sessions.releaseAgent(target) }
        return true
    }

    private fun <T : ApplicationPopupState.Open> installPopup(created: T): T {
        val replaced = mutablePopup.value
        mutablePopup.value = created
        (replaced as? ApplicationPopupState.Open)?.let(::closePopupChild)
        return created
    }

    private fun closePopupOwnedBy(target: AgentTabViewModel) {
        val current = mutablePopup.value as? ApplicationPopupState.Open ?: return
        val ownsTarget = when (current) {
            is ApplicationPopupState.Settings -> current.owner === target
            is ApplicationPopupState.RenameSession -> current.viewModel.target === target
            is ApplicationPopupState.WorkingDirectory ->
                workingDirectoryOwner?.let { (popup, owner) -> popup === current && owner === target } == true

            is ApplicationPopupState.Login -> current.returnTo.owner === target
            is ApplicationPopupState.DeleteSession -> false
        }
        if (ownsTarget) {
            mutablePopup.value = ApplicationPopupState.Closed
            closePopupChild(current)
        }
    }

    private fun closeDeletePopupFor(rootAgentId: AgentId) {
        val current = mutablePopup.value as? ApplicationPopupState.DeleteSession ?: return
        if (current.viewModel.rootAgentId == rootAgentId) {
            mutablePopup.value = ApplicationPopupState.Closed
            closePopupChild(current)
        }
    }

    private suspend fun deleteSessionLocked(rootAgentId: AgentId): Boolean {
        if (!canDeleteOpenRoot(rootAgentId)) return false
        val current = mutableNavigation.value
        val removed = current.tabs.filterIsInstance<ApplicationTab.BuiltInAgent>()
            .filter { current.rootAgentIdOf(it.tab) == rootAgentId }
        val deleted = sessions.delete(rootAgentId)
        if (!deleted) return false
        removed.forEach { closePopupOwnedBy(it.tab) }
        val remaining = current.tabs - removed.toSet()
        publishNavigation(current.afterRemoval(remaining))
        removed.forEach { stopObservingTurnErrors(it.tab) }
        closeDeletePopupFor(rootAgentId)
        withContext(NonCancellable) {
            removed.forEach {
                // The registry's successful delete already releases the root binding.
                if (it.tab !is PersistedSessionViewModel) sessions.releaseAgent(it.tab)
            }
        }
        return true
    }

    override fun canDeleteOpenRoot(rootAgentId: AgentId): Boolean {
        val current = navigation.value
        return current.builtInTabs.none { tab ->
            val turn = tab.agent.value?.turnState?.value
            turn != null && turn != TurnState.NotActive && current.rootAgentIdOf(tab) == rootAgentId
        }
    }

    private fun ApplicationNavigationState.afterRemoval(
        remaining: List<ApplicationTab>,
    ): ApplicationNavigationState {
        val next = when (val selected = selection) {
            ApplicationTabSelection.NewSession -> selected
            is ApplicationTabSelection.SelectedTab -> {
                val surviving = remaining.indexOfFirst { it === selectedApplicationTab }
                when {
                    remaining.isEmpty() -> ApplicationTabSelection.NewSession
                    surviving >= 0 -> ApplicationTabSelection.SelectedTab(surviving)
                    else -> ApplicationTabSelection.SelectedTab(selected.index.coerceAtMost(remaining.lastIndex))
                }
            }
        }
        // A closed parent may be reopened from a surviving child. Keep only the
        // observed return links reachable from surviving tabs, never a binding.
        val reachable = mutableSetOf<AgentId>()
        for (tab in remaining.filterIsInstance<ApplicationTab.BuiltInAgent>()) {
            var id: AgentId? = tab.tab.agentId
            while (id != null && reachable.add(id)) id = parentAgentIds[id]
        }
        return ApplicationNavigationState(remaining, next, parentAgentIds.filterKeys { it in reachable })
    }

    private fun isCurrentPage(target: AgentPageActionTarget): Boolean =
        !closed.value && mutableNavigation.value.selectedTab === target.tab &&
            target.tab.agent.value === target.agent && target.isCurrent()

    private fun requireOwned(target: PersistedSessionViewModel) {
        require(mutableNavigation.value.builtInTabs.any { child -> child === target }) {
            "Popup target is not owned by this application."
        }
    }

    private fun requireOwned(target: ExecutionSettingsEditor): AgentTabViewModel? {
        if (target === newSession) return null
        return requireNotNull(mutableNavigation.value.builtInTabs.firstOrNull { child ->
            child === target || child.agent.value === target
        }) { "Working-directory target is not owned by this application." }
    }

    private fun closeOwnedResources() {
        if (!closed.compareAndSet(false, true)) return
        subagentsSidebar?.setVisible(false)
        commandOwner.cancel()
        if (lazyCatalog.isInitialized()) lazyCatalog.value?.close()
        if (lazyTasks.isInitialized()) lazyTasks.value?.close()
        if (lazySchedules.isInitialized()) lazySchedules.value?.close()
        (mutablePopup.value as? ApplicationPopupState.Open)?.let(::closePopupChild)
        mutablePopup.value = ApplicationPopupState.Closed
        newSession.close()
        for (tab in mutableNavigation.value.tabs.asReversed()) {
            when (tab) {
                is ApplicationTab.BuiltInAgent -> tab.tab.close()
            }
        }
    }

    private fun closePopupChild(popup: ApplicationPopupState.Open) {
        if (workingDirectoryOwner?.first === popup) {
            workingDirectoryOwner = null
        }
        when (popup) {
            is ApplicationPopupState.DeleteSession -> popup.viewModel.close()
            is ApplicationPopupState.Login -> {
                popup.viewModel.close()
                popup.returnTo.viewModel.close()
            }
            is ApplicationPopupState.RenameSession -> popup.viewModel.close()
            is ApplicationPopupState.Settings -> popup.viewModel.close()
            is ApplicationPopupState.WorkingDirectory -> popup.viewModel.close()
        }
    }

    private fun ensureOpen() {
        check(!closed.value) { "Application ViewModel is closed." }
        commandOwner.ensureActive()
    }
}

private class ApplicationSessionRenameAdapter(
    override val target: PersistedSessionViewModel,
    private val child: SessionRenameViewModel = createSessionRenameViewModel(
        target.name.value,
        SessionRenameDependencies(target::rename),
    ),
) : RenameSessionPopupViewModel, SessionRenameViewModel by child
