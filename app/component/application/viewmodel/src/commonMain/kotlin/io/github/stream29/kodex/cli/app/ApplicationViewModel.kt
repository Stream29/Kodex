package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.acp.AcpSessionTabViewModel
import io.github.stream29.kodex.app.acp.createAcpSessionTabViewModel
import io.github.stream29.kodex.app.agent.contract.AgentLifecycleState
import io.github.stream29.kodex.app.agent.contract.AgentSettingsViewModel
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
import io.github.stream29.kodex.app.session.contract.CreatedSession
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
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef
import io.github.stream29.kodex.app.sessioncatalog.contract.createSessionGroupsViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.createTasksCatalogViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.settings.contract.SettingsViewModelArguments
import io.github.stream29.kodex.app.settings.contract.SettingsViewModelFactory
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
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
    acpBusiness: AcpBusiness?,
    schedules: SchedulesCatalogPort?,
): ApplicationViewModel = ApplicationViewModelImpl(
    sessions, newSessionFactory,
    settingsFactory, loginFactory, { path, _ -> createDirectoryPicker(path) }, newSessionArguments,
    ownerScope, sessionGroups, acpBusiness, schedules,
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
    acpBusiness: AcpBusiness?,
    schedules: SchedulesCatalogPort?,
): ApplicationViewModel = ApplicationViewModelImpl(
    sessions, newSessionFactory,
    settingsFactory, loginFactory, createDirectoryPicker, newSessionArguments,
    ownerScope, sessionGroups, acpBusiness, schedules,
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
    private val acpBusiness: AcpBusiness? = null,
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
            when (val ref = row.ref) {
                is SessionRef.BuiltIn -> commandMutex.withLock {
                    ensureOpen()
                    val tab = sessionGroups?.open(ref.rootAgentId, row.name, row.environmentId)
                        ?: sessions.open(ref.rootAgentId)
                    ensureOpen()
                    selectOpened(tab)
                }
                is SessionRef.Acp -> openAcpSession(ref.sessionId)
            }
        }

        override suspend fun rename(row: SessionCatalogRow) {
            commandMutex.withLock {
                ensureOpen()
                val ref = row.ref
                val tab = if (ref is SessionRef.BuiltIn) {
                    check(sessionGroups?.isCurrentRoot(ref.rootAgentId) != false) { "The original Session no longer exists." }
                    navigation.value.builtInTabs.filterIsInstance<PersistedSessionViewModel>()
                        .firstOrNull { it.agentId == ref.rootAgentId }
                } else null
                lateinit var popup: ApplicationPopupState.RenameSession
                val child = createSessionRenameViewModel(row.name.orEmpty(), SessionRenameDependencies { name ->
                    commandMutex.withLock {
                        ensureOpen()
                        if (mutablePopup.value !== popup) throw CancellationException("Rename is no longer current.")
                        when (ref) {
                            is SessionRef.BuiltIn -> sessionGroups?.rename(ref.rootAgentId, name) ?: checkNotNull(tab).rename(name)
                            is SessionRef.Acp -> {
                                val updated = checkNotNull(acpBusiness).renameSession(ref.sessionId, name)
                                findAcpTab(ref.sessionId)?.applySessionMetadata(updated.updatedAt, title = updated.title)
                            }
                        }
                    }
                })
                popup = ApplicationPopupState.RenameSession(object : RenameSessionPopupViewModel, SessionRenameViewModel by child {
                    override val target = tab
                })
                installPopup(popup)
            }
        }

        override suspend fun setArchived(ref: SessionRef, archived: Boolean) {
            commandMutex.withLock {
                ensureOpen()
                when (ref) {
                    is SessionRef.BuiltIn -> {
                        check(sessionGroups?.isCurrentRoot(ref.rootAgentId) != false) { "The original Session no longer exists." }
                        if (archived) sessions.archive(ref.rootAgentId) else sessions.unarchive(ref.rootAgentId)
                    }
                    is SessionRef.Acp -> {
                        val updated = checkNotNull(acpBusiness).setArchived(ref.sessionId, archived)
                        findAcpTab(ref.sessionId)?.applySessionMetadata(updated.updatedAt, archived = updated.archived)
                    }
                }
            }
        }

        override suspend fun requestDelete(row: SessionCatalogRow) {
            commandMutex.withLock {
                ensureOpen()
                if (row.running) return@withLock
                installDeleteSessionPopup(row.ref, row.name) { ref ->
                    when (ref) {
                        is SessionRef.BuiltIn -> sessionGroups?.isCurrentRoot(ref.rootAgentId) != false &&
                            deleteSessionLocked(ref.rootAgentId)
                        is SessionRef.Acp -> deleteAcpLocked(ref.sessionId)
                    }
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
    private var acpPopupOwner: Pair<ApplicationPopupState.Open, AcpSessionTabViewModel>? = null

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

    override suspend fun openAcpSession(sessionId: AcpSessionId): AcpSessionTabViewModel? = commandMutex.withLock {
        ensureOpen()
        selectAcpLocked(sessionId)?.tab
    }

    private fun selectAcpLocked(sessionId: AcpSessionId): ApplicationTab.AcpSession? {
        val business = acpBusiness ?: return null
        val current = mutableNavigation.value
        val index = current.tabs.indexOfFirst { it is ApplicationTab.AcpSession && it.tab.sessionId == sessionId }
        if (index >= 0) {
            mutableNavigation.value = current.copy(selection = ApplicationTabSelection.SelectedTab(index))
            return current.tabs[index] as ApplicationTab.AcpSession
        }
        val opened = ApplicationTab.AcpSession(createAcpSessionTabViewModel(commands, business, sessionId))
        mutableNavigation.value = current.copy(
            tabs = current.tabs + opened,
            selection = ApplicationTabSelection.SelectedTab(current.tabs.size),
        )
        return opened
    }

    private fun findAcpTab(sessionId: AcpSessionId): AcpSessionTabViewModel? =
        navigation.value.tabs.filterIsInstance<ApplicationTab.AcpSession>().firstOrNull { it.tab.sessionId == sessionId }?.tab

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

    override suspend fun selectAcpTab(target: AcpSessionTabViewModel): Boolean =
        selectTabMatching { it is ApplicationTab.AcpSession && it.tab === target }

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

    override suspend fun closeAcpTab(sessionId: AcpSessionId): Boolean = closeAcpTabMatching { it.sessionId == sessionId }

    override suspend fun closeAcpTab(target: AcpSessionTabViewModel): Boolean = closeAcpTabMatching { it === target }

    private suspend fun closeAcpTabMatching(matches: (AcpSessionTabViewModel) -> Boolean): Boolean = commandMutex.withLock {
        ensureOpen()
        closeAcpTabLocked(matches)
    }

    private fun closeAcpTabLocked(matches: (AcpSessionTabViewModel) -> Boolean): Boolean {
        val current = mutableNavigation.value
        val index = current.tabs.indexOfFirst { it is ApplicationTab.AcpSession && matches(it.tab) }
        if (index < 0) return false
        val remaining = current.tabs.toMutableList()
        val removed = remaining.removeAt(index) as ApplicationTab.AcpSession
        acpPopupOwner?.let { (popup, owner) -> if (owner === removed.tab) dismissPopup(popup) }
        mutableNavigation.value = current.afterRemoval(remaining)
        removed.tab.close()
        return true
    }

    private fun ownsAcpTab(target: AcpSessionTabViewModel): Boolean =
        mutableNavigation.value.tabs.any { it is ApplicationTab.AcpSession && it.tab === target }

    override suspend fun closeAndArchiveAcpSession(target: AcpSessionTabViewModel): Boolean =
        setAcpArchived(target, archived = true)

    override suspend fun unarchiveAcpSession(target: AcpSessionTabViewModel): Boolean =
        setAcpArchived(target, archived = false)

    private suspend fun setAcpArchived(target: AcpSessionTabViewModel, archived: Boolean): Boolean = commandMutex.withLock {
        ensureOpen()
        val business = acpBusiness ?: return@withLock false
        if (!ownsAcpTab(target)) return@withLock false
        val summary = target.state.value.session ?: return@withLock false
        if (summary.archived == archived) return@withLock false
        val updated = business.setArchived(target.sessionId, archived)
        if (archived) {
            closeAcpTabLocked { it === target }
        } else {
            target.applySessionMetadata(updated.updatedAt, archived = updated.archived)
        }
        true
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
                when (persisted) {
                    is CreatedSession.BuiltIn -> selectOpened(persisted.session).selectedApplicationTab
                    is CreatedSession.Acp -> checkNotNull(selectAcpLocked(persisted.sessionId))
                }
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
            val initialCwd = initialSnapshot?.workingDirectory ?: agent.settings.value.cwd
            val isRootAgent = target.tab is PersistedSessionViewModel &&
                target.tab.rootAgent.value === agent &&
                mutableNavigation.value.parentAgentIds[target.tab.agentId] == null
            val canChangeEnv = isRootAgent && newSession.environments.value.isNotEmpty()
            val created = ApplicationPopupState.WorkingDirectory(createWorkspaceDirectoryViewModel(
                initialEnvironmentId = envId,
                initialDirectory = initialCwd,
                environments = newSession.environments,
                canChangeEnvironment = canChangeEnv,
                createPicker = createDirectoryPicker,
            ) { chosenEnvId, cwd ->
                check(isCurrentPage(target)) { "The working directory changed. Open the picker again." }
                check(agent.workspaceSyncState.value is AgentWorkspaceSyncState.Synced) {
                    "Workspace is unsynced. Retry workspace sync before changing the working directory."
                }
                if (chosenEnvId == envId && agent.workspace.value == null) {
                    check(resolveEnvironmentId(target.tab, agent) == envId && agent.settings.value.cwd == initialCwd) {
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

    override suspend fun openRenameAcpSessionPopup(
        target: AcpSessionTabViewModel,
    ): ApplicationPopupState.RenameSession? = commandMutex.withLock {
        ensureOpen()
        val business = acpBusiness ?: return@withLock null
        if (!ownsAcpTab(target)) return@withLock null
        val summary = target.state.value.session ?: return@withLock null
        lateinit var popup: ApplicationPopupState.RenameSession
        val child = createSessionRenameViewModel(summary.title, SessionRenameDependencies { title ->
            commandMutex.withLock {
                ensureOpen()
                if (mutablePopup.value !== popup || !ownsAcpTab(target)) {
                    throw CancellationException("ACP Rename confirmation is no longer current.")
                }
                val updated = business.renameSession(target.sessionId, title)
                target.applySessionMetadata(updated.updatedAt, title = updated.title)
            }
        })
        popup = ApplicationPopupState.RenameSession(object : RenameSessionPopupViewModel, SessionRenameViewModel by child {
            override val target: PersistedSessionViewModel? = null
        })
        installAcpPopup(popup, target)
    }

    override suspend fun openDeleteAcpSessionPopup(
        target: AcpSessionTabViewModel,
    ): ApplicationPopupState.DeleteSession? = commandMutex.withLock {
        ensureOpen()
        if (acpBusiness == null) return@withLock null
        if (!ownsAcpTab(target)) return@withLock null
        val summary = target.state.value.session ?: return@withLock null
        if (summary.state.isBusy()) return@withLock null
        installDeleteSessionPopup(SessionRef.Acp(target.sessionId), summary.title.takeUnless { it.isBlank() }) {
            ownsAcpTab(target) && deleteAcpLocked(target.sessionId)
        }.also { acpPopupOwner = it to target }
    }

    private suspend fun deleteAcpLocked(sessionId: AcpSessionId): Boolean {
        val business = acpBusiness ?: return false
        if (findAcpTab(sessionId)?.state?.value?.session?.state?.isBusy() == true) return false
        // The backend guards the actual running/attaching state, including unopened tabs.
        if (!business.deleteSession(sessionId)) return false
        closeAcpTabLocked { it.sessionId == sessionId }
        closeDeletePopupFor(SessionRef.Acp(sessionId))
        return true
    }

    private fun AcpSessionStateValue.isBusy() =
        this is AcpSessionStateValue.Running || this is AcpSessionStateValue.Attaching

    private fun <T : ApplicationPopupState.Open> installAcpPopup(popup: T, target: AcpSessionTabViewModel): T =
        installPopup(popup).also { acpPopupOwner = it to target }

    override suspend fun openDeleteSessionPopup(
        rootAgentId: AgentId,
    ): ApplicationPopupState.DeleteSession = commandMutex.withLock {
        ensureOpen()
        val target = mutableNavigation.value.builtInTabs
            .filterIsInstance<PersistedSessionViewModel>()
            .firstOrNull { child -> child.rootAgentId == rootAgentId }
        installDeleteSessionPopup(SessionRef.BuiltIn(rootAgentId), target?.name?.value) { deleteSessionLocked(rootAgentId) }
    }

    override suspend fun openDeleteSessionPopup(
        target: PersistedSessionViewModel,
    ): ApplicationPopupState.DeleteSession? = commandMutex.withLock {
        ensureOpen()
        if (navigation.value.builtInTabs.none { it === target }) return@withLock null
        installDeleteSessionPopup(SessionRef.BuiltIn(target.rootAgentId), target.name.value) {
            navigation.value.builtInTabs.any { it === target } && deleteSessionLocked(target.rootAgentId)
        }
    }

    private fun installDeleteSessionPopup(
        ref: SessionRef, name: String?, delete: suspend (SessionRef) -> Boolean,
    ): ApplicationPopupState.DeleteSession {
        lateinit var popup: ApplicationPopupState.DeleteSession
        popup = ApplicationPopupState.DeleteSession(createSessionDeleteViewModel(ref, name, SessionDeleteDependencies {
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
        target: AgentSettingsViewModel,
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
        val initialCwd = draftWorkspace?.directory ?: target.settings.value.cwd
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

    private fun closeDeletePopupFor(ref: SessionRef) {
        val current = mutablePopup.value as? ApplicationPopupState.DeleteSession ?: return
        if (current.viewModel.ref == ref) {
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
        closeDeletePopupFor(SessionRef.BuiltIn(rootAgentId))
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

    private fun requireOwned(target: AgentSettingsViewModel): AgentTabViewModel? {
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
                is ApplicationTab.AcpSession -> tab.tab.close()
            }
        }
    }

    private fun closePopupChild(popup: ApplicationPopupState.Open) {
        if (workingDirectoryOwner?.first === popup) {
            workingDirectoryOwner = null
        }
        if (acpPopupOwner?.first === popup) acpPopupOwner = null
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
