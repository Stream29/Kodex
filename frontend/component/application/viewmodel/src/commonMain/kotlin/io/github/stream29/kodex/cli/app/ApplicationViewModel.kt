package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.ChildKind
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.agent.contract.AgentCoreSyncState
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.*
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.contract.*
import io.github.stream29.kodex.app.sessioncatalog.contract.*
import io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.sessiondelete.createSessionDeleteViewModel
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteDependencies
import io.github.stream29.kodex.frontend.component.settings.viewmodel.sessionrename.createSessionRenameViewModel
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameDependencies
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.pathpicker.contract.RecentDirectoriesRegistry
import io.github.stream29.kodex.app.pathpicker.contract.createRecentDirectoriesRegistry
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.app.schedules.createSchedulesCatalogViewModel
import io.github.stream29.kodex.app.workingdirectory.createWorkspaceDirectoryViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModel
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.NewSessionViewModelFactory
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabRegistry
import io.github.stream29.kodex.app.session.contract.AgentTabRole
import io.github.stream29.kodex.frontend.component.session.contract.PersistedSessionLifecycleState
import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.app.settings.contract.GlobalSettingsEffect
import io.github.stream29.kodex.app.settings.contract.SettingsViewModelFactory
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

public actual fun createApplicationViewModel(
    sessions: AgentTabRegistry,
    newSessionFactory: NewSessionViewModelFactory,
    settingsFactory: SettingsViewModelFactory,
    loginFactory: OpenAiLoginViewModelFactory,
    createDirectoryPicker: (initialDirectory: String, environmentId: String) -> DirectoryPickerViewModel,
    newSessionArguments: NewSessionViewModelArguments,
    ownerScope: CoroutineScope,
    summaryStore: AgentSummaryStore,
    sessionGroups: SessionGroupReads?,
    schedules: SchedulesCatalogPort?,
    subagents: SubagentReads?,
    turnErrors: Flow<AgentTurnError>,
    toastHost: FrontendToastHost?,
    environmentFilesPort: EnvironmentFilesPort?,
    recentDirectories: RecentDirectoriesRegistry?,
    initialWorkspaceSeed: WorkspaceLocalSeed?,
): ApplicationViewModel = ApplicationViewModelImpl(
    sessions, newSessionFactory,
    settingsFactory, loginFactory, createDirectoryPicker, newSessionArguments,
    ownerScope, summaryStore, sessionGroups, schedules, subagents, turnErrors, toastHost, environmentFilesPort,
    recentDirectories, initialWorkspaceSeed,
)

/**
 * Owns only application navigation, popup identity, and child lifetimes.
 *
 * Serialize local admission and publication, never remote reads or writes.
 * Submission additionally has nonqueueing admission and an Application-owned lifetime.
 */
internal class ApplicationViewModelImpl(
    private val sessions: AgentTabRegistry,
    newSessionFactory: NewSessionViewModelFactory,
    private val settingsFactory: SettingsViewModelFactory,
    private val loginFactory: OpenAiLoginViewModelFactory,
    private val createDirectoryPicker: (String, String) -> DirectoryPickerViewModel,
    newSessionArguments: NewSessionViewModelArguments,
    ownerScope: CoroutineScope,
    private val summaryStore: AgentSummaryStore,
    private val sessionGroups: SessionGroupReads? = null,
    private val schedules: SchedulesCatalogPort? = null,
    subagents: SubagentReads? = null,
    turnErrors: Flow<AgentTurnError> = emptyFlow(),
    toastHost: FrontendToastHost? = null,
    environmentFilesPort: EnvironmentFilesPort? = null,
    recentDirectories: RecentDirectoriesRegistry? = null,
    private val initialWorkspaceSeed: WorkspaceLocalSeed? = null,
) : ApplicationViewModel {
    private val commandMutex = Mutex()
    private var pendingOpen: PendingOpen? = null
    // Selecting New Session can leave the initial navigation snapshot unchanged.
    private var newSessionExplicitlySelected = false
    private val submissionGate = MutableStateFlow(false)
    private val parent = requireNotNull(ownerScope.coroutineContext[Job]) {
        "Application commands require a frontend owner."
    }
    override val newSession: NewSessionViewModel = newSessionFactory.create(
        newSessionArguments.copy(submitting = submissionGate.asStateFlow()),
    )
    private val commandOwner = SupervisorJob(parent)
    private val commands = CoroutineScope(ownerScope.coroutineContext + commandOwner)
    private val closed = MutableStateFlow(false)
    override val toastHost: FrontendToastHost = toastHost ?: FrontendToastHost(commands)
    override val recentDirectories: RecentDirectoriesRegistry =
        recentDirectories ?: createRecentDirectoriesRegistry(initialWorkspaceSeed?.recentDirectories.orEmpty())
    override val environmentFiles = environmentFilesPort?.let {
        EnvironmentFilesViewModelImpl(commands, it, initialWorkspaceSeed?.environmentFileFolds.orEmpty())
    }
    override val environmentPreview: EnvironmentPreviewViewModel? =
        environmentFilesPort?.let { EnvironmentPreviewViewModelImpl(commands, it) }
    override val environmentFileReader: EnvironmentFileReader? = environmentFilesPort
    override fun subscribeSummaries(observer: (Map<AgentId, AgentSummary>) -> Unit) = summaryStore.subscribe(observer)
    override val summaries = summaryStore.summaries
    private val AgentTabViewModel.role get() = summaries.value[agentId]?.role ?: AgentTabRole.Resolving
    private val catalogActions = object : SessionGroupActions {
        override val store = summaryStore
        override suspend fun open(rootAgentId: AgentId) { openSession(rootAgentId) }
        override suspend fun rename(rootAgentId: AgentId) {
            openRename(rootAgentId, navigation.value.tabs.firstOrNull { it.agentId == rootAgentId && it.agent.value != null })
        }

        override suspend fun setArchived(rootAgentId: AgentId, archived: Boolean) {
            currentCoroutineContext().ensureActive()
            ensureOpen()
            val accepted = commands.async(start = CoroutineStart.UNDISPATCHED) {
                currentCoroutineContext().ensureActive()
                if (archived) sessions.archiveSession(rootAgentId) else sessions.unarchiveSession(rootAgentId)
            }
            awaitAccepted(accepted)
        }

        override suspend fun requestDelete(rootAgentId: AgentId) { openDelete(rootAgentId, null) }

        override suspend fun requestNewSession(environmentId: String?, cwd: String?) = openNewSession(environmentId, cwd)
    }
    private val lazyCatalog = lazy { sessionGroups?.takeUnless { closed.value }?.let {
        createSessionGroupsViewModel(commands, it, catalogActions, initialWorkspaceSeed?.sessionCatalogFolds)
    } }
    private val lazyTasks = lazy { sessionGroups?.takeUnless { closed.value }?.let {
        createTasksCatalogViewModel(commands, it, catalogActions, initialWorkspaceSeed?.tasksCatalogFolds)
    } }
    override val sessionCatalog: SessionGroupsViewModel? get() = lazyCatalog.value
    override val tasksCatalog get() = lazyTasks.value
    private val lazySchedules = lazy {
        schedules?.takeUnless { closed.value }?.let { port ->
            createSchedulesCatalogViewModel(commands, port, catalogActions, initialWorkspaceSeed?.schedulesCatalogFolds)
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

    override val navigation: StateFlow<ApplicationNavigationState> =
        mutableNavigation.asStateFlow()
    override val popup: StateFlow<ApplicationPopupState> = mutablePopup.asStateFlow()
    override val subagentsSidebar = subagents?.let {
        SubagentsSidebarViewModelImpl(commands, it, summaryStore, { navigation.value.selectedTab }, { target ->
            ensureOpen()
            sessions.resumeAgent(target)
        }, navigate = { source, target, relation, valid ->
            navigateFromAgent(target, relation) {
                !closed.value && navigation.value.selectedTab === source && valid()
            }
        })
    }

    init {
        commandOwner.invokeOnCompletion { closeOwnedResources() }
        commands.launch(start = CoroutineStart.UNDISPATCHED) {
            turnErrors.collect { (id, error) ->
                if (!closed.value && navigation.value.tabs.any { it.agentId == id && it.activated }) {
                    this@ApplicationViewModelImpl.toastHost.show(
                        "Agent #${id.value}: ${error.kind} (${error.code}), command ${error.commandId}\n${error.message}",
                        FrontendToastSeverity.Error,
                        key = "turn-error:${id.value}:${error.commandId}:${error.kind}:${error.code}",
                    )
                }
            }
        }
        commands.launch(start = CoroutineStart.UNDISPATCHED) {
            sessions.initialNotFoundBatches.collect { missing ->
                if (closed.value) return@collect
                val byId = missing.associateBy { it.agentId }
                removeTabs(initialNotFound = true) { tabs ->
                    tabs.partitionRemoval { tab -> byId[tab.agentId] === tab }
                }
            }
        }
        environmentFiles?.let { files ->
            commands.launch {
                newSession.environments.collect { inventory ->
                    val location = files.state.value.location ?: return@collect
                    val name = inventory.firstOrNull { it.environmentId.value == location.environmentId }?.displayName
                    if (location.environmentName != name) {
                        files.selectLocation(location.copy(environmentName = name))
                    }
                }
            }
        }
    }

    override suspend fun openSession(rootAgentId: AgentId): AgentTabViewModel = commandMutex.withLock {
        ensureOpen()
        val tab = sessions.acquire(rootAgentId)
        selectOpened(tab)
        tab
    }

    override suspend fun beginSessionOpen(rootAgentId: AgentId): SessionOpenHandle = commandMutex.withLock {
        currentCoroutineContext().ensureActive()
        ensureOpen()
        PendingOpen(rootAgentId).also { pendingOpen = it }
    }

    private inner class PendingOpen(val root: AgentId) : SessionOpenHandle {
        override suspend fun tryOpen(valid: () -> Boolean): SessionOpenResult = guardedSelect(root, null) {
            when {
                pendingOpen !== this -> SessionOpenResult.Superseded
                !valid() -> SessionOpenResult.Recheck
                else -> null
            }
        }
    }

    override suspend fun restoreTabs(
        expected: ApplicationNavigationState, agentIds: List<AgentId>, selected: AgentId?,
    ) {
        var tabs: List<AgentTabViewModel> = emptyList()
        try {
            commandMutex.withLock {
                ensureOpen()
                if (newSessionExplicitlySelected || navigation.value !== expected || expected.tabs.isNotEmpty()) return
                try {
                    tabs = sessions.acquireRestored(agentIds)
                    currentCoroutineContext().ensureActive()
                    ensureOpen()
                    val index = tabs.indexOfFirst { it.agentId == selected }
                    val selection = if (index < 0) ApplicationTabSelection.NewSession else ApplicationTabSelection.SelectedTab(index)
                    publishNavigation(
                        ApplicationNavigationState(tabs, selection, origin = ApplicationNavigationOrigin.Restore),
                    )
                } catch (failure: Throwable) {
                    if (tabs.isNotEmpty()) {
                        withContext(NonCancellable) {
                            try {
                                sessions.releaseAll(tabs)
                            } catch (rollbackError: Throwable) {
                                if (failure !== rollbackError) failure.addSuppressed(rollbackError)
                            }
                        }
                    }
                    throw failure
                }
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                for (tab in tabs) {
                    try {
                        tab.shutdown()
                    } catch (shutdownError: Throwable) {
                        if (failure !== shutdownError) failure.addSuppressed(shutdownError)
                    }
                }
            }
            throw failure
        }
    }

    private fun selectOpened(opened: AgentTabViewModel, relation: Pair<AgentId, AgentId>? = null): ApplicationNavigationState {
        val current = mutableNavigation.value
        val index = current.tabs.indexOfFirst { it.agentId == opened.agentId }
        check(index < 0 || current.tabs[index] === opened) {
            "Registry changed the open handle for Agent ${opened.agentId}."
        }
        val parents = if (relation == null) current.returnLinks else current.returnLinks + relation
        val selection = ApplicationTabSelection.SelectedTab(if (index < 0) current.tabs.size else index)
        val changed = index < 0 || selection != current.selection
        val next = current.copy(
            tabs = if (index < 0) current.tabs + opened else current.tabs,
            selection = selection,
            returnLinks = parents,
            origin = if (changed) ApplicationNavigationOrigin.Command else current.origin,
        )
        pendingOpen = null
        publishNavigation(next)
        return mutableNavigation.value
    }

    private fun publishNavigation(next: ApplicationNavigationState) {
        mutableNavigation.value = next
        next.selectedTab?.activate()
        subagentsSidebar?.selectionChanged()
    }

    private fun parentOf(id: AgentId): AgentId? {
        val parent = summaries.value[id]?.parentAgentId ?: return navigation.value.returnLinks[id]
        return parent.value
    }

    private fun isValidChildAncestry(parentId: AgentId, childAgentId: AgentId): Boolean {
        if (parentId == childAgentId) return false
        val knownParent = parentOf(childAgentId)
        if (knownParent != null && knownParent != parentId) return false
        var ancestor = parentOf(parentId)
        val visited = mutableSetOf<AgentId>()
        while (ancestor != null) {
            if (ancestor == childAgentId || !visited.add(ancestor)) return false
            ancestor = parentOf(ancestor)
        }
        return true
    }

    override suspend fun enterChild(source: AgentPageActionTarget, childAgentId: AgentId, origin: ChildNavigationOrigin) {
        navigateFromAgent(childAgentId, childAgentId to source.tab.agentId) {
            isCurrentPage(source) && when (origin) {
                is ChildNavigationOrigin.HistoryIndex -> {
                    val history = source.agent.historyIndex
                    val window = history.display.value.window
                    val partIndex = origin.partIndex
                    window.revision == origin.revision && history.contains(origin.generation, origin.index) &&
                        if (partIndex == null) window.entriesAt(origin.index).any { it.createdChildAgentId == childAgentId }
                        else window.entryAtOrNull(origin.index, partIndex)?.createdChildAgentId == childAgentId
                }
                is ChildNavigationOrigin.MainHistory ->
                    source.agent.history.containsSubagent(origin.generation, origin.rowKey, childAgentId)
            }
        }
    }

    override suspend fun returnToParent(source: AgentPageActionTarget, anchor: ChildKind?) {
        val snapshot = navigation.value
        val selected = commandMutex.withLock {
            ensureOpen()
            if (navigation.value !== snapshot || !isCurrentPage(source)) return@withLock null
            val parentId = parentOf(source.tab.agentId) ?: return@withLock null
            val parent = sessions.acquire(parentId)
            selectOpened(parent, relation = null)
        } ?: return
        if (anchor == null) return
        val parent = requireNotNull(selected.selectedTab)
        val binding = parent.agent.value?.takeIf { parent.lifecycle.value == PersistedSessionLifecycleState.Open }
            ?: awaitParentBinding(parent, selected, source)
            ?: return
        fun stillCurrent() = !closed.value && navigation.value === selected &&
            source.tab.agent.value === source.agent &&
            source.agent.lifecycle.value == AgentLifecycleState.Open &&
            parent.agent.value === binding
        if (!stillCurrent()) return
        parent.locateChildEvent(binding, source.tab.agentId, anchor, ::stillCurrent)
    }

    private sealed interface ParentBindingOutcome {
        data class Ready(val agent: AgentViewModel) : ParentBindingOutcome
        data object Abandoned : ParentBindingOutcome
    }

    private suspend fun awaitParentBinding(
        parent: AgentTabViewModel,
        selected: ApplicationNavigationState,
        source: AgentPageActionTarget,
    ): AgentViewModel? = combine(
        combine(closed, navigation, source.tab.agent, source.agent.lifecycle) { isClosed, nav, srcAgent, srcLifecycle ->
            !isClosed && nav === selected && srcAgent === source.agent && srcLifecycle == AgentLifecycleState.Open
        },
        parent.agent,
        parent.lifecycle,
    ) { valid, binding, lifecycle ->
        when {
            !valid -> ParentBindingOutcome.Abandoned
            lifecycle is PersistedSessionLifecycleState.Failed || lifecycle == PersistedSessionLifecycleState.Closed ->
                ParentBindingOutcome.Abandoned
            binding != null && lifecycle == PersistedSessionLifecycleState.Open -> ParentBindingOutcome.Ready(binding)
            else -> null
        }
    }.filterNotNull().first().let { (it as? ParentBindingOutcome.Ready)?.agent }

    /**
     * Admit and publish selection immediately under the command lock without waiting for remote binding readiness.
     * Publish only against the original navigation snapshot, including an away-and-back switch.
     */
    private suspend fun navigateFromAgent(
        agentId: AgentId,
        relation: Pair<AgentId, AgentId>?,
        valid: () -> Boolean,
    ): Boolean {
        val snapshot = navigation.value
        return guardedSelect(agentId, relation) {
            if (navigation.value === snapshot && valid() &&
                (relation == null || isValidChildAncestry(relation.second, relation.first))
            ) null else SessionOpenResult.Superseded
        } == SessionOpenResult.Selected
    }

    private suspend fun guardedSelect(
        agentId: AgentId,
        relation: Pair<AgentId, AgentId>?,
        rejection: () -> SessionOpenResult?,
    ): SessionOpenResult {
        val caller = currentCoroutineContext()
        fun checkAdmission(): SessionOpenResult? {
            caller.ensureActive()
            ensureOpen()
            return rejection()
        }

        var primary: Throwable? = null
        suspend fun cleanup(action: suspend () -> Unit) {
            try {
                withContext(NonCancellable) { action() }
            } catch (error: Throwable) {
                primary = combineFailure(primary, error)
            }
        }

        var abandoned: AgentTabViewModel? = null
        val result = commandMutex.withLock {
            checkAdmission()?.let { return@withLock it }
            val tab = sessions.acquire(agentId)
            val rejected = try {
                checkAdmission() ?: run {
                    selectOpened(tab, relation)
                    return@withLock SessionOpenResult.Selected
                }
            } catch (error: Throwable) {
                primary = error
                null
            }
            // Activation can throw after publication. Never release a published or reused tab.
            if (navigation.value.tabs.none { it === tab }) {
                abandoned = tab
                cleanup { sessions.release(tab) }
            }
            rejected
        }
        abandoned?.let { tab -> cleanup { tab.shutdown() } }
        primary?.let { throw it }
        if (result == SessionOpenResult.Recheck) {
            caller.ensureActive()
            ensureOpen()
        }
        return checkNotNull(result)
    }

    override suspend fun selectTab(target: AgentTabViewModel): Boolean = commandMutex.withLock {
        ensureOpen()
        val current = mutableNavigation.value
        val index = current.tabs.indexOfFirst { it === target }
        if (index < 0) return@withLock false
        pendingOpen = null
        val selection = ApplicationTabSelection.SelectedTab(index)
        if (current.selection != selection) {
            publishNavigation(current.copy(selection = selection, origin = ApplicationNavigationOrigin.Command))
        }
        true
    }

    override suspend fun openNewSession(environmentId: String?, cwd: String?) {
        ensureOpen()
        if (environmentId != null && cwd != null) newSession.updateEnvironmentAndDirectory(environmentId, cwd)
        else if (environmentId != null) newSession.selectEnvironment(environmentId)
        else if (cwd != null) newSession.updateWorkingDirectory(cwd)
        newSession.refreshAcpClients()
        commandMutex.withLock {
            ensureOpen()
            val current = mutableNavigation.value
            val selection = ApplicationTabSelection.NewSession
            val next = if (current.selection == selection) current else
                current.copy(selection = selection, origin = ApplicationNavigationOrigin.Command)
            newSessionExplicitlySelected = true
            pendingOpen = null
            publishNavigation(next)
        }
    }

    override suspend fun closeTab(target: AgentTabViewModel): Boolean =
        removeTabs { tabs -> tabs.partitionRemoval { it === target } }

    override suspend fun closeOtherTabs(target: AgentTabViewModel): Boolean =
        removeTabs { tabs ->
            if (tabs.size <= 1 || tabs.indexOfFirst { it === target } < 0) null
            else tabs.partitionRemoval { it !== target }
        }

    override suspend fun closeCompletedAgentTabs(): Boolean =
        removeTabs { tabs ->
            val table = summaries.value
            tabs.partitionRemoval { tab -> table[tab.agentId].isCompletedAgentTab }
        }

    override suspend fun closeAllTabs(): Boolean =
        removeTabs { tabs -> if (tabs.isEmpty()) null else TabPartition(removed = tabs, remaining = emptyList()) }

    override suspend fun archiveSession(
        target: AgentTabViewModel,
        closeTab: Boolean,
    ): Boolean {
        ensureOpen()
        val binding = target.agent.value
        if (!ownsBinding(target, binding, AgentTabRole.Root)) return false
        sessions.archiveSession(target.agentId)
        if (closeTab) {
            removeTabs { tabs ->
                if (!ownsBinding(target, binding, AgentTabRole.Root)) null
                else tabs.partitionRemoval { it === target }
            }
        }
        return true
    }

    override suspend fun unarchiveSession(target: AgentTabViewModel): Boolean {
        ensureOpen()
        if (!ownsBinding(target, target.agent.value, AgentTabRole.Root)) return false
        sessions.unarchiveSession(target.agentId)
        return true
    }

    override suspend fun resumeAgent(target: AgentTabViewModel): Boolean {
        ensureOpen()
        val role = target.role as? AgentTabRole.Subagent ?: return false
        if (!ownsBinding(target, target.agent.value, role)) return false
        sessions.resumeAgent(target.agentId)
        return true
    }

    override suspend fun submitNewSession(expectedRevision: Long): AgentTabViewModel? {
        ensureOpen()
        currentCoroutineContext().ensureActive()
        if (!submissionGate.compareAndSet(expect = false, update = true)) return null
        // This Deferred belongs to Application, never to the renderer/caller Job.
        // Completion resets admission even if shutdown cancels it before its body starts.
        val accepted = commands.async {
            commandMutex.withLock {
                ensureOpen()
                val input = newSession.composer.state.value
                if (input.revision != expectedRevision || input.text.isBlank()) return@async null
            }
            // Creation and first-turn admission run outside the navigation lock.
            val persisted = newSession.submit(expectedRevision) { id ->
                commandMutex.withLock {
                    ensureOpen()
                    val tab = sessions.acquire(id)
                    selectOpened(tab)
                    tab
                }
            } ?: return@async null
            // A late receipt must not reselect or reopen a tab the user left.
            navigation.value.tabs.firstOrNull { it === persisted }
        }
        accepted.invokeOnCompletion { submissionGate.value = false }
        return awaitAccepted(accepted)
    }

    override val identity = settingsFactory.identity

    override fun createSessionEditor(target: AgentPageActionTarget) =
        settingsFactory.createSessionEditor(target.tab, target.agent) { isCurrentPage(target) }

    override suspend fun openSettings(initialPage: SettingsNavState): ApplicationPopupState.Settings? = commandMutex.withLock {
        ensureOpen()
        installPopup(ApplicationPopupState.Settings(settingsFactory.create(initialPage)))
    }

    override fun initializeEnvironmentFiles() {
        val files = environmentFiles ?: return
        if (files.state.value.location != null || !commandOwner.isActive) return
        val agent = navigation.value.selectedTab?.agent?.value ?: return
        val cwd = agent.settings.value.cwd
        val name = workspaceEnvironmentName(cwd.environmentId)
            ?: agent.environment.value?.takeIf { it.environmentId.value == cwd.environmentId }?.displayName
        files.selectLocation(EnvironmentFilesLocation(cwd.environmentId, name, cwd.path))
    }

    override suspend fun openWorkingDirectory(target: WorkingDirectoryTarget): ApplicationPopupState.WorkingDirectory? =
        commandMutex.withLock {
            ensureOpen()
            val page = target as? AgentPageActionTarget
            val agent = page?.agent
            if (page != null) {
                if (!isCurrentPage(page)) return@withLock null
                check(page.agent.coreSync.value == AgentCoreSyncState.Ready) { "The Agent is not synchronized." }
            }
            val files = if (target == WorkingDirectoryTarget.EnvironmentFiles) {
                initializeEnvironmentFiles()
                environmentFiles ?: return@withLock null
            } else null
            val location = files?.state?.value?.location
            val draft = newSession.settings.value.cwd
            val workspace = agent?.let { it.pendingWorkspace.value ?: it.settings.value.cwd } ?: draft
            val envId = location?.environmentId ?: workspace?.environmentId ?: newSession.environmentId.value
            val directory = location?.rootDirectory ?: workspace?.path ?: "~"
            lateinit var created: ApplicationPopupState.WorkingDirectory
            val child = createWorkspaceDirectoryViewModel(
                initialEnvironmentId = envId, initialDirectory = directory.ifBlank { "~" },
                environments = newSession.environments, canChangeEnvironment = true, createPicker = createDirectoryPicker,
                recentDirectories = recentDirectories,
            ) { chosen, cwd ->
                ensureOpen()
                if (page != null) {
                    check(mutablePopup.value === created && isCurrentPage(page)) {
                        "The working directory changed. Open the picker again."
                    }
                    updateAgentDirectory(page.agent, envId, directory, chosen, cwd)
                } else commandMutex.withLock {
                    ensureOpen()
                    check(mutablePopup.value === created) { "The directory picker is no longer current." }
                    if (files != null) {
                        check(chosen.isNotBlank()) { "Select an execution environment to browse Files." }
                        files.selectLocation(EnvironmentFilesLocation(chosen, workspaceEnvironmentName(chosen), cwd))
                    } else {
                        check(newSession.settings.value.cwd == draft) { "The workspace changed. Open the picker again." }
                        if (chosen.isEmpty()) newSession.updateWorkingDirectory(cwd)
                        else newSession.updateEnvironmentAndDirectory(chosen, cwd)
                    }
                }
            }
            created = ApplicationPopupState.WorkingDirectory(child, page?.tab)
            installPopup(created)
        }

    private fun workspaceEnvironmentName(environmentId: String): String? =
        newSession.environments.value.firstOrNull { it.environmentId.value == environmentId }?.displayName

    override suspend fun openRename(rootAgentId: AgentId, ownerTab: AgentTabViewModel?) =
        renamePopup(rootAgentId, ownerTab)

    private suspend fun renamePopup(rootAgentId: AgentId, tab: AgentTabViewModel?) = commandMutex.withLock {
        ensureOpen()
        val binding = tab?.agent?.value
        if (tab != null) require(tab.agentId == rootAgentId && ownsBinding(tab, binding, AgentTabRole.Root))
        lateinit var popup: ApplicationPopupState.RenameSession
        val name = summaries.value[rootAgentId]?.displayTitle().orEmpty()
        val child = createSessionRenameViewModel(name, SessionRenameDependencies { next ->
            ensureOpen()
            if (mutablePopup.value !== popup || tab != null && !ownsBinding(tab, binding, AgentTabRole.Root)) {
                throw CancellationException("Rename is no longer current.")
            }
            sessions.renameAgent(rootAgentId, next)
        })
        popup = ApplicationPopupState.RenameSession(child, tab)
        installPopup(popup)
    }

    override suspend fun openDelete(rootAgentId: AgentId, ownerTab: AgentTabViewModel?) =
        deletePopup(rootAgentId, ownerTab)

    private suspend fun deletePopup(rootAgentId: AgentId, tab: AgentTabViewModel?) = commandMutex.withLock {
        ensureOpen()
        val binding = tab?.agent?.value
        fun allowed() = (tab == null || tab.agentId == rootAgentId && ownsBinding(tab, binding, AgentTabRole.Root)) &&
            canDeleteOpenRoot(rootAgentId)
        if (!allowed()) return@withLock null
        lateinit var popup: ApplicationPopupState.DeleteSession
        val name = summaries.value[rootAgentId]?.displayTitle()
        val child = createSessionDeleteViewModel(rootAgentId, name, SessionDeleteDependencies {
            ensureOpen()
            check(mutablePopup.value === popup && allowed()) {
                "Conditions changed. No delete request was sent for that attempt."
            }
            if (!sessions.delete(it)) return@SessionDeleteDependencies false
            withContext(NonCancellable) {
                if (!closed.value) {
                    removeTabs { tabs ->
                        val table = summaries.value
                        tabs.partitionRemoval { it.agentId == rootAgentId || table[it.agentId]?.rootAgentId == rootAgentId }
                    }
                }
                dismissPopup(popup)
            }
            true
        })
        popup = ApplicationPopupState.DeleteSession(child, tab)
        installPopup(popup)
    }

    override suspend fun openLogin(
        returnTo: ApplicationPopupState.Settings,
        target: GlobalSettingsEffect.OpenLogin,
    ): ApplicationPopupState.Login =
        commandMutex.withLock {
            ensureOpen()
            check(mutablePopup.value === returnTo) {
                "OpenAI Login can only return to the current Settings popup."
            }
            val created = ApplicationPopupState.Login(
                viewModel = loginFactory.create(target.target, target.scope),
                returnTo = returnTo,
            )
            if (!mutablePopup.compareAndSet(returnTo, created)) {
                created.viewModel.close()
                error("Settings is no longer current.")
            }
            created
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
        val replacement = (current as? ApplicationPopupState.Login)?.returnTo ?: ApplicationPopupState.Closed
        if (!mutablePopup.compareAndSet(current, replacement)) return false
        if (current is ApplicationPopupState.Login) current.viewModel.close() else current.closeOwnedTree()
        if (current is ApplicationPopupState.Settings) newSession.refreshAcpClients()
        return true
    }

    override suspend fun shutdown() {
        closeOwnedResources()
        commandOwner.join()
        sessions.shutdown()
    }

    override fun close() {
        closeOwnedResources()
    }

    private suspend fun <T> awaitAccepted(accepted: Deferred<T>): T {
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

    private data class TabPartition(
        val removed: List<AgentTabViewModel>,
        val remaining: List<AgentTabViewModel>,
    )

    private fun List<AgentTabViewModel>.partitionRemoval(
        shouldRemove: (AgentTabViewModel) -> Boolean,
    ): TabPartition? {
        var removed: MutableList<AgentTabViewModel>? = null
        var remaining: MutableList<AgentTabViewModel>? = null
        for (index in indices) {
            val tab = this[index]
            if (shouldRemove(tab)) {
                if (removed == null) {
                    removed = mutableListOf()
                    remaining = ArrayList(index)
                    for (prefix in 0 until index) remaining.add(this[prefix])
                }
                removed.add(tab)
            } else {
                remaining?.add(tab)
            }
        }
        val removedList = removed ?: return null
        return TabPartition(removed = removedList, remaining = checkNotNull(remaining))
    }

    private suspend fun removeTabs(
        initialNotFound: Boolean = false,
        partitionTabs: (List<AgentTabViewModel>) -> TabPartition?,
    ): Boolean {
        var primary: Throwable? = null
        val removed = commandMutex.withLock {
            ensureOpen()
            val current = navigation.value
            val partition = partitionTabs(current.tabs)
            if (partition == null || partition.removed.isEmpty()) return false
            withContext(NonCancellable) {
                val next = current.afterRemoval(partition, initialNotFound)
                for (tab in partition.removed) {
                    newSession.detachFirstSubmit(tab.agentId)
                    closePopupTree(tab)
                }
                try {
                    sessions.releaseAll(partition.removed)
                } catch (error: Throwable) {
                    primary = combineFailure(primary, error)
                }
                val candidate = pendingOpen
                if (!initialNotFound && candidate != null &&
                    partition.removed.any { it === current.selectedTab || it.agentId == candidate.root }
                ) {
                    pendingOpen = null
                }
                try {
                    publishNavigation(next)
                } catch (error: Throwable) {
                    primary = combineFailure(primary, error)
                }
            }
            partition.removed
        }
        withContext(NonCancellable) {
            for (tab in removed) {
                try {
                    tab.shutdown()
                } catch (error: Throwable) {
                    primary = combineFailure(primary, error)
                }
            }
        }
        primary?.let { throw it }
        return true
    }

    private fun <T : ApplicationPopupState.Open> installPopup(created: T): T {
        var replaced: ApplicationPopupState
        do { replaced = mutablePopup.value } while (!mutablePopup.compareAndSet(replaced, created))
        (replaced as? ApplicationPopupState.Open)?.closeOwnedTree()
        if (closed.value) closePopupTree()
        return created
    }

    private fun closePopupTree(target: AgentTabViewModel? = null) {
        while (true) {
            val current = mutablePopup.value as? ApplicationPopupState.Open ?: return
            if (target != null && current.owner !== target) return
            if (mutablePopup.compareAndSet(current, ApplicationPopupState.Closed)) return current.closeOwnedTree()
        }
    }

    override fun canDeleteOpenRoot(rootAgentId: AgentId): Boolean {
        val table = summaries.value
        if (!table[rootAgentId].isIdleForDeletion) return false
        return navigation.value.tabs.none { tab ->
            val summary = table[tab.agentId]
            if (summary.blocksDeletionAsOpenTab(rootAgentId)) return@none true
            if (tab.agentId == rootAgentId && summary?.role != AgentTabRole.Root) return@none true
            val agent = tab.agent.value
            val turn = agent?.turnState?.value
            val awaiting = agent?.state?.value?.value?.durablePosition is AgentStateValue.AwaitPending
            summary?.rootAgentId == rootAgentId && ((turn != null && turn != TurnState.NotActive) || awaiting)
        }
    }

    private fun ApplicationNavigationState.afterRemoval(
        partition: TabPartition,
        initialNotFound: Boolean,
    ): ApplicationNavigationState {
        val (removed, remaining) = partition
        val next = when (val selected = selection) {
            ApplicationTabSelection.NewSession -> selected
            is ApplicationTabSelection.SelectedTab -> {
                val surviving = remaining.indexOfFirst { it === selectedTab }
                when {
                    remaining.isEmpty() -> ApplicationTabSelection.NewSession
                    surviving >= 0 -> ApplicationTabSelection.SelectedTab(surviving)
                    else -> {
                        // Sequential closes select the first surviving right neighbor, then the last left one.
                        val removedBefore = if (initialNotFound) removed.indexOfFirst { it === selectedTab } else 0
                        val fallback = (selected.index - removedBefore).coerceAtMost(remaining.lastIndex)
                        ApplicationTabSelection.SelectedTab(fallback)
                    }
                }
            }
        }
        // A closed parent may be reopened from a surviving child. Keep only the
        // observed return links reachable from surviving tabs, never a binding.
        val links = mutableMapOf<AgentId, AgentId>()
        for (tab in remaining) {
            var id = tab.agentId
            while (id !in links) {
                val parent = parentOf(id) ?: break
                links[id] = parent
                id = parent
            }
        }
        val source = if (!initialNotFound) ApplicationNavigationOrigin.Command else {
            origin as? ApplicationNavigationOrigin.InitialNotFound ?: ApplicationNavigationOrigin.InitialNotFound(
                agentIds = tabs.map { it.agentId },
                selected = selectedTab?.agentId,
                fromRestore = origin == ApplicationNavigationOrigin.Restore,
            )
        }
        return ApplicationNavigationState(remaining, next, links, source)
    }

    private fun isCurrentPage(target: AgentPageActionTarget): Boolean =
        !closed.value && mutableNavigation.value.selectedTab === target.tab &&
            target.tab.agent.value === target.agent && target.isCurrent()

    private fun ownsBinding(target: AgentTabViewModel, binding: AgentViewModel?, role: AgentTabRole): Boolean =
        !closed.value && binding != null && target.agent.value === binding &&
            target.role == role && binding.lifecycle.value == AgentLifecycleState.Open &&
            target.lifecycle.value == PersistedSessionLifecycleState.Open &&
            navigation.value.tabs.any { it === target }

    private fun closeOwnedResources() {
        if (!closed.compareAndSet(false, true)) return
        subagentsSidebar?.setVisible(false)
        commandOwner.cancel()
        if (lazyCatalog.isInitialized()) lazyCatalog.value?.close()
        if (lazyTasks.isInitialized()) lazyTasks.value?.close()
        if (lazySchedules.isInitialized()) lazySchedules.value?.close()
        closePopupTree()
        newSession.close()
        mutableNavigation.value.tabs.asReversed().forEach { it.close() }
    }

    private fun ApplicationPopupState.Open.closeOwnedTree() {
        when (this) {
            is ApplicationPopupState.DeleteSession -> viewModel.close()
            is ApplicationPopupState.Login -> try { viewModel.close() } finally { returnTo.closeOwnedTree() }
            is ApplicationPopupState.RenameSession -> viewModel.close()
            is ApplicationPopupState.Settings -> viewModel.close()
            is ApplicationPopupState.WorkingDirectory -> viewModel.close()
        }
    }

    private fun ensureOpen() {
        check(!closed.value) { "Application ViewModel is closed." }
        commandOwner.ensureActive()
    }
}

private fun combineFailure(primary: Throwable?, error: Throwable): Throwable {
    if (primary == null) return error
    if (primary !== error) primary.addSuppressed(error)
    return primary
}
