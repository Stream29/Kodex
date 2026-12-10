package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.agent.contract.AgentSettingsViewModel
import io.github.stream29.kodex.app.agent.contract.ExecutionSettingsEditor
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.AgentWorkspaceSyncState
import io.github.stream29.kodex.app.application.contract.AgentPageActionTarget
import io.github.stream29.kodex.app.application.contract.ApplicationNavigationState
import io.github.stream29.kodex.app.application.contract.ApplicationTab
import io.github.stream29.kodex.app.application.contract.ApplicationTabSelection
import io.github.stream29.kodex.app.application.contract.ApplicationPopupState
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationSessionCatalog
import io.github.stream29.kodex.app.sessiondelete.createSessionDeleteViewModel
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteDependencies
import io.github.stream29.kodex.app.sessionrename.createSessionRenameViewModel
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameDependencies
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.application.contract.RenameSessionPopupViewModel
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.app.schedules.createSchedulesCatalogViewModel
import io.github.stream29.kodex.app.workingdirectory.createWorkingDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.createWorkspaceDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.createTargetDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryDependencies
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
): ApplicationViewModel = ApplicationViewModelImpl(
    sessions, newSessionFactory,
    settingsFactory, loginFactory, { path, _ -> createDirectoryPicker(path) }, newSessionArguments,
    ownerScope, sessionGroups, schedules,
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
): ApplicationViewModel = ApplicationViewModelImpl(
    sessions, newSessionFactory,
    settingsFactory, loginFactory, createDirectoryPicker, newSessionArguments,
    ownerScope, sessionGroups, schedules,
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
    private val historyMutex = Mutex()
    private val submissionGate = Mutex()
    private val parent = requireNotNull(ownerScope.coroutineContext[Job]) {
        "Application commands require a frontend owner."
    }
    override val newSession: NewSessionViewModel = newSessionFactory.create(newSessionArguments)
    private val commandOwner = SupervisorJob(parent)
    private val commands = CoroutineScope(ownerScope.coroutineContext + commandOwner)
    private val closed = MutableStateFlow(false)
    private val catalogActions = object : SessionGroupActions {
        override suspend fun open(row: SessionCatalogRow) {
            commandMutex.withLock {
                ensureOpen()
                val tab = sessionGroups?.open(row.rootAgentId, row.name, row.environmentId)
                    ?: sessions.open(row.rootAgentId)
                ensureOpen()
                selectOpened(tab)
            }
        }

        override suspend fun rename(row: SessionCatalogRow) {
            commandMutex.withLock {
                ensureOpen()
                val rootAgentId = row.rootAgentId
                check(sessionGroups?.isCurrentRoot(rootAgentId) != false) { "The original Session no longer exists." }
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
                check(sessionGroups?.isCurrentRoot(rootAgentId) != false) { "The original Session no longer exists." }
                if (archived) sessions.archive(rootAgentId) else sessions.unarchive(rootAgentId)
            }
        }

        override suspend fun requestDelete(row: SessionCatalogRow) {
            commandMutex.withLock {
                ensureOpen()
                if (row.running) return@withLock
                installDeleteSessionPopup(row.rootAgentId, row.name) { id ->
                    sessionGroups?.isCurrentRoot(id) != false && deleteSessionLocked(id)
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

    init {
        commandOwner.invokeOnCompletion { closeOwnedResources() }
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

    private fun selectOpened(opened: AgentTabViewModel, parentAgentId: AgentId? = null): ApplicationNavigationState {
        val current = mutableNavigation.value
        val index = current.tabs.indexOfFirst { it is ApplicationTab.BuiltInAgent && it.tab.agentId == opened.agentId }
        check(index < 0 || (current.tabs[index] as ApplicationTab.BuiltInAgent).tab === opened) {
            "Registry changed the open handle for Agent ${opened.agentId}."
        }
        val next = current.copy(
            tabs = if (index < 0) current.tabs + ApplicationTab.BuiltInAgent(opened) else current.tabs,
            selection = ApplicationTabSelection.SelectedTab(if (index < 0) current.tabs.size else index),
            parentAgentIds = if (parentAgentId == null) current.parentAgentIds
                else current.parentAgentIds + (opened.agentId to parentAgentId),
        )
        mutableNavigation.value = next
        return mutableNavigation.value
    }

    override suspend fun enterChild(
        source: AgentPageActionTarget, index: Int, generation: Long, revision: Long, childAgentId: AgentId,
    ) {
        if (source.tab.agentId == childAgentId) return
        fun matchesRow(): Boolean {
            val parents = navigation.value.parentAgentIds
            val knownParent = parents[childAgentId]
            if (knownParent != null && knownParent != source.tab.agentId) return false
            var ancestor = parents[source.tab.agentId]
            val visited = mutableSetOf<AgentId>()
            while (ancestor != null && visited.add(ancestor)) {
                if (ancestor == childAgentId) return false
                ancestor = parents[ancestor]
            }
            val history = source.agent.historyIndex
            val window = history.window.value
            return window.revision == revision && history.contains(generation, index) &&
                window.entryAtOrNull(index)?.createdChildAgentId == childAgentId
        }
        navigateFromHistory(source, childAgentId, parentAgentId = source.tab.agentId, valid = ::matchesRow)
    }

    override suspend fun returnToParent(source: AgentPageActionTarget, anchor: AgentParentAnchor) {
        val parentId = navigation.value.parentAgentIds[source.tab.agentId] ?: return
        val selected = navigateFromHistory(source, parentId, parentAgentId = null) {
            navigation.value.parentAgentIds[source.tab.agentId] == parentId
        } ?: return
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
    private suspend fun navigateFromHistory(
        source: AgentPageActionTarget,
        agentId: AgentId,
        parentAgentId: AgentId?,
        beforePublish: suspend () -> Unit = {},
        valid: () -> Boolean,
    ): ApplicationNavigationState? {
        val snapshot = navigation.value
        val waiter = currentCoroutineContext()
        fun isCurrent() = waiter.isActive && navigation.value === snapshot && isCurrentPage(source) && valid()
        return commands.async {
            historyMutex.withLock history@{
                if (!isCurrent()) return@history null
                var opened: AgentTabViewModel? = null
                var retained = false
                try {
                    beforePublish()
                    if (!isCurrent()) return@history null
                    val target = snapshot.builtInTabs.firstOrNull { it.agentId == agentId }
                        ?: sessions.openAgent(agentId).also { opened = it }
                    if (!isCurrent()) return@history null
                    beforePublish()
                    commandMutex.withLock publish@{
                        if (!isCurrent()) return@publish null
                        currentCoroutineContext().ensureActive()
                        selectOpened(target, parentAgentId).also { retained = true }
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
            mutableNavigation.value = current.copy(selection = ApplicationTabSelection.SelectedTab(index))
        }
        true
    }

    override suspend fun openNewSession(environmentId: String?, cwd: String?): Unit = commandMutex.withLock {
        ensureOpen()
        if (environmentId != null) newSession.selectWorkspace(WorkspaceTarget.BuiltIn(environmentId), cwd)
        else if (cwd != null) newSession.updateWorkingDirectory(cwd)
        newSession.refreshWorkspaceTargets()
        mutableNavigation.value = mutableNavigation.value.copy(selection = ApplicationTabSelection.NewSession)
    }

    override suspend fun closeTab(target: AgentTabViewModel): Boolean = commandMutex.withLock {
        ensureOpen()
        closeTabLocked(target)
    }

    override suspend fun closeAndArchiveSession(
        target: PersistedSessionViewModel,
    ): Boolean = commandMutex.withLock {
        ensureOpen()
        if (mutableNavigation.value.builtInTabs.none { child -> child === target }) {
            return@withLock false
        }
        sessions.archive(target.rootAgentId)
        check(closeTabLocked(target)) {
            "Persisted Session tab disappeared during a serialized close-and-archive command."
        }
        true
    }

    override suspend fun submitNewSession(expectedRevision: Long): ApplicationTab? {
        ensureOpen()
        currentCoroutineContext().ensureActive()
        if (!submissionGate.tryLock()) return null
        // This Deferred belongs to Application, never to the renderer/caller Job.
        // Completion unlocks admission even if shutdown cancels it before its body starts.
        val accepted = commands.async {
            commandMutex.withLock {
                ensureOpen()
                val input = newSession.composer.state.value
                if (input.revision != expectedRevision || input.text.length == 0) return@withLock null
                val persisted = newSession.submit(expectedRevision) ?: return@withLock null
                currentCoroutineContext().ensureActive()
                ensureOpen()
                selectOpened(persisted).selectedApplicationTab
            }
        }
        accepted.invokeOnCompletion { submissionGate.unlock() }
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
            check(agent.workspaceSyncState.value is AgentWorkspaceSyncState.Synced) {
                "Workspace is unsynced. Retry workspace sync before changing the working directory."
            }
            val initialSnapshot = agent.workspace.value
            val envId = initialSnapshot?.environmentId ?: resolveEnvironmentId(target.tab, agent)
            val initialCwd = initialSnapshot?.path ?: agent.settings.value.cwd.path
            newSession.refreshWorkspaceTargets()
            val created = if (newSession.workspaceTargets.value.isNotEmpty()) {
                val currentRunner = agent.settings.value.runner.providerConfig
                val initialTarget = when (currentRunner) {
                    is AgentProviderConfig.Acp -> WorkspaceTarget.AcpClient(currentRunner.clientConfigId, envId)
                    is AgentProviderConfig.Responses -> WorkspaceTarget.BuiltIn(envId)
                }
                ApplicationPopupState.WorkingDirectory(createTargetDirectoryViewModel(
                    initialTarget = initialTarget,
                    initialDirectory = initialCwd,
                    targets = newSession.workspaceTargets,
                    createPicker = createDirectoryPicker,
                ) { selectedTarget, cwd ->
                    check(isCurrentPage(target)) { "The working directory changed. Open the picker again." }
                    check(agent.workspaceSyncState.value is AgentWorkspaceSyncState.Synced) {
                        "Workspace is unsynced. Retry workspace sync before changing the working directory."
                    }
                    val latestRunner = agent.settings.value.runner.providerConfig
                    val targetEnvId = selectedTarget.environmentId.ifEmpty { envId }
                    val targetRunner = when (selectedTarget) {
                        is WorkspaceTarget.AcpClient -> {
                            if (latestRunner is AgentProviderConfig.Acp && latestRunner.clientConfigId == selectedTarget.clientConfigId) {
                                latestRunner
                            } else {
                                AgentProviderConfig.Acp(selectedTarget.clientConfigId)
                            }
                        }
                        is WorkspaceTarget.BuiltIn -> {
                            if (latestRunner is AgentProviderConfig.Responses) {
                                latestRunner
                            } else {
                                val defaults = newSession.settings.value.providerConfig as? AgentProviderSelection.Responses
                                    ?: KodexNewSessionSettings().providerConfig as AgentProviderSelection.Responses
                                val id = defaults.providerId ?: agent.providerCatalog.value.firstOrNull {
                                    ProviderCapability.Llm in it.provider.capabilities
                                }?.provider?.id ?: error("No Responses provider is configured.")
                                defaults.bind(id)
                            }
                        }
                    }
                    try {
                        agent.reconfigureExecution(
                            targetCwd = AgentCwd(targetEnvId, cwd),
                            targetProviderConfig = targetRunner,
                        )
                    } catch (unsupported: UnsupportedOperationException) {
                        if (selectedTarget == initialTarget) {
                            if (targetEnvId == envId && agent.workspace.value == null) {
                                check(resolveEnvironmentId(target.tab, agent) == envId && agent.settings.value.cwd.path == initialCwd) {
                                    "The working directory changed. Open the picker again."
                                }
                                agent.updateWorkingDirectory(cwd)
                            } else {
                                agent.updateWorkspace(
                                    expectedEnvironmentId = envId,
                                    expectedWorkingDirectory = initialCwd,
                                    targetEnvironmentId = targetEnvId,
                                    targetWorkingDirectory = cwd,
                                )
                            }
                        } else if (selectedTarget is WorkspaceTarget.BuiltIn && initialTarget is WorkspaceTarget.BuiltIn) {
                            agent.updateWorkspace(
                                expectedEnvironmentId = envId,
                                expectedWorkingDirectory = initialCwd,
                                targetEnvironmentId = targetEnvId,
                                targetWorkingDirectory = cwd,
                            )
                        } else {
                            throw unsupported
                        }
                    }
                })
            } else {
                ApplicationPopupState.WorkingDirectory(createWorkspaceDirectoryViewModel(
                    initialEnvironmentId = envId,
                    initialDirectory = initialCwd,
                    environments = newSession.environments,
                    canChangeEnvironment = true,
                    createPicker = createDirectoryPicker,
                ) { chosenEnvId, cwd ->
                    check(isCurrentPage(target)) { "The working directory changed. Open the picker again." }
                    check(agent.workspaceSyncState.value is AgentWorkspaceSyncState.Synced) {
                        "Workspace is unsynced. Retry workspace sync before changing the working directory."
                    }
                    if (chosenEnvId == envId && agent.workspace.value == null) {
                        check(resolveEnvironmentId(target.tab, agent) == envId && agent.settings.value.cwd.path == initialCwd) {
                            "The working directory changed. Open the picker again."
                        }
                        agent.updateWorkingDirectory(cwd)
                    } else {
                        agent.updateWorkspace(
                            expectedEnvironmentId = envId,
                            expectedWorkingDirectory = initialCwd,
                            targetEnvironmentId = chosenEnvId.ifEmpty { envId },
                            targetWorkingDirectory = cwd,
                        )
                    }
                })
            }
            workingDirectoryOwner = created to target.tab
            installPopup(created)
        }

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
    ): ApplicationPopupState.DeleteSession = commandMutex.withLock {
        ensureOpen()
        val target = mutableNavigation.value.builtInTabs
            .filterIsInstance<PersistedSessionViewModel>()
            .firstOrNull { child -> child.rootAgentId == rootAgentId }
        installDeleteSessionPopup(rootAgentId, target?.name?.value) { deleteSessionLocked(rootAgentId) }
    }

    override suspend fun openDeleteSessionPopup(
        target: PersistedSessionViewModel,
    ): ApplicationPopupState.DeleteSession? = commandMutex.withLock {
        ensureOpen()
        if (navigation.value.builtInTabs.none { it === target }) return@withLock null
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
            check(targetAgent.workspaceSyncState.value is AgentWorkspaceSyncState.Synced) {
                "Workspace is unsynced. Retry workspace sync before changing the working directory."
            }
        }
        val draftWorkspace = if (target === newSession) newSession.workspace?.value else null
        val envId = when {
            target === newSession -> draftWorkspace?.environmentId ?: newSession.environmentId.value
            sessionOwner != null -> resolveEnvironmentId(sessionOwner, target as? AgentViewModel)
            target is AgentViewModel -> target.environmentId.value
            target is AgentTabViewModel -> target.environmentId.value
            else -> ""
        }
        val initialCwd = draftWorkspace?.directory ?: if (target === newSession) {
            newSession.settings.value.cwd.path
        } else {
            (target as AgentSettingsViewModel).settings.value.cwd.path
        }
        val selection = if (target === newSession) {
            newSession.refreshWorkspaceTargets()
            lateinit var popup: ApplicationPopupState.WorkingDirectory
            val picker = createTargetDirectoryViewModel(
                initialTarget = draftWorkspace?.selectedTarget ?: WorkspaceTarget.BuiltIn(envId),
                initialDirectory = initialCwd.ifBlank { "~" },
                targets = newSession.workspaceTargets,
                createPicker = createDirectoryPicker,
            ) { selectedTarget, cwd ->
                commandMutex.withLock {
                    ensureOpen()
                    check(mutablePopup.value === popup && newSession.workspace?.value == draftWorkspace) {
                        "The workspace changed. Open the picker again."
                    }
                    if (selectedTarget == WorkspaceTarget.BuiltIn("")) newSession.updateWorkingDirectory(cwd)
                    else newSession.selectWorkspace(selectedTarget, cwd)
                }
            }
            popup = ApplicationPopupState.WorkingDirectory(picker)
            return@withLock installPopup(popup)
        } else {
            createWorkingDirectoryViewModel(
                picker = createDirectoryPicker(initialCwd, envId),
                dependencies = WorkingDirectoryDependencies { cwd ->
                    if (targetAgent != null) {
                        check(targetAgent.workspaceSyncState.value is AgentWorkspaceSyncState.Synced) {
                            "Workspace is unsynced. Retry workspace sync before changing the working directory."
                        }
                    }
                    target.updateWorkingDirectory(cwd)
                },
            )
        }
        val created = ApplicationPopupState.WorkingDirectory(selection)
        workingDirectoryOwner = sessionOwner?.let { created to it }
        installPopup(created)
    }

    private fun resolveEnvironmentId(tab: AgentTabViewModel, agent: AgentViewModel?): String {
        val agentEnv = agent?.environmentId?.value?.trim()?.takeIf(String::isNotEmpty)
        if (agentEnv != null) return agentEnv
        val tabEnv = tab.environmentId.value.trim()
        if (tabEnv.isNotEmpty()) return tabEnv
        val parents = mutableNavigation.value.parentAgentIds
        var ancestor = parents[tab.agentId]
        val visited = mutableSetOf<AgentId>()
        while (ancestor != null && visited.add(ancestor)) {
            val ancestorTab = mutableNavigation.value.builtInTabs.firstOrNull { it.agentId == ancestor }
            if (ancestorTab != null) {
                val ancestorEnv = ancestorTab.environmentId.value.trim()
                if (ancestorEnv.isNotEmpty()) return ancestorEnv
            }
            ancestor = parents[ancestor]
        }
        return tabEnv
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
        if (current is ApplicationPopupState.Settings) newSession.refreshWorkspaceTargets()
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
        mutableNavigation.value = current.afterRemoval(remaining)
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
        val current = mutableNavigation.value
        val removed = current.tabs.filterIsInstance<ApplicationTab.BuiltInAgent>()
            .filter { (it.tab as? PersistedSessionViewModel)?.rootAgentId == rootAgentId }
        removed.forEach { closePopupOwnedBy(it.tab) }
        val deleted = sessions.delete(rootAgentId)
        if (!deleted) return false
        val remaining = current.tabs - removed.toSet()
        mutableNavigation.value = current.afterRemoval(remaining)
        closeDeletePopupFor(rootAgentId)
        return true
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
