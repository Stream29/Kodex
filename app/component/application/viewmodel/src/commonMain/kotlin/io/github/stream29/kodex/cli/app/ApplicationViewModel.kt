package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.app.application.contract.AcpSessionDeleteViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.acp.AcpSessionTabViewModel
import io.github.stream29.kodex.app.acp.createAcpCatalogViewModel
import io.github.stream29.kodex.app.acp.createAcpSessionTabViewModel
import io.github.stream29.kodex.app.acp.createNewAcpSessionViewModel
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
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerLoadState
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerViewModel
import io.github.stream29.kodex.app.schedules.ScheduleCatalogFocus
import io.github.stream29.kodex.app.schedules.ScheduleSessionKey
import io.github.stream29.kodex.app.schedules.SchedulesCatalogPort
import io.github.stream29.kodex.app.schedules.createSchedulesCatalogViewModel
import io.github.stream29.kodex.app.workingdirectory.createWorkingDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.createWorkspaceDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryDependencies
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelFactory
import io.github.stream29.kodex.app.session.contract.AgentParentAnchor
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModelRegistry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupActions
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.createSessionGroupsViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.settings.contract.SettingsViewModelArguments
import io.github.stream29.kodex.app.settings.contract.SettingsViewModelFactory
import io.github.stream29.kodex.app.settings.contract.OpenAiLoginViewModelFactory
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.contract.http.AcpBusiness
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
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
    private val lazyCatalog = lazy {
        sessionGroups?.let { reads ->
            createSessionGroupsViewModel(commands, reads, object : SessionGroupActions {
                override suspend fun open(entry: SessionCatalogEntry) = commandMutex.withLock {
                    ensureOpen()
                    val tab = reads.open(entry)
                    ensureOpen()
                    selectOpened(tab)
                    Unit
                }

                override suspend fun rename(entry: SessionCatalogEntry) = commandMutex.withLock {
                    ensureOpen()
                    check(reads.isCurrentRoot(entry)) { "The original Session no longer exists." }
                    val tabOwner = navigation.value.builtInTabs.filterIsInstance<PersistedSessionViewModel>()
                        .firstOrNull { it.agentId == entry.rootAgentId }
                    val child = createSessionRenameViewModel(entry.name.orEmpty(), SessionRenameDependencies { name ->
                        reads.rename(entry, name)
                    })
                    val adapter = object : RenameSessionPopupViewModel, SessionRenameViewModel by child {
                        override val target: PersistedSessionViewModel? = tabOwner
                    }
                    installPopup(ApplicationPopupState.RenameSession(adapter))
                    Unit
                }

                override suspend fun setArchived(entry: SessionCatalogEntry, archived: Boolean) = commandMutex.withLock {
                    ensureOpen()
                    check(reads.isCurrentRoot(entry)) { "The original Session no longer exists." }
                    if (archived) sessions.archive(entry.rootAgentId) else sessions.unarchive(entry.rootAgentId)
                }

                override suspend fun delete(entry: SessionCatalogEntry): Boolean = commandMutex.withLock {
                    ensureOpen()
                    reads.isCurrentRoot(entry) && deleteSessionLocked(entry.rootAgentId)
                }
            })
        }
    }
    override val sessionCatalog: SessionGroupsViewModel? get() = lazyCatalog.value
    private val closed = MutableStateFlow(false)
    private val lazyAcpCatalog = lazy {
        acpBusiness?.takeUnless { closed.value }?.let { business ->
            createAcpCatalogViewModel(
                commands, business,
                onOpenSession = { sessionId -> commands.launch { openAcpSession(sessionId) } },
                onNewSession = { environmentName, cwd -> commands.launch { selectNewAcpSession(environmentName, cwd) } },
                onNewSessionForClient = { clientConfigId, cwd ->
                    commands.launch { selectNewAcpSessionForClient(clientConfigId, cwd) }
                },
            )
        }
    }
    private val lazyNewAcpSession = lazy {
        acpBusiness?.takeUnless { closed.value }?.let { business ->
            createNewAcpSessionViewModel(
                commands, business, ::resolveAcpDefaultDirectory,
                onCreated = { sessionId ->
                    commands.launch {
                        openAcpSession(sessionId)
                        if (lazyAcpCatalog.isInitialized()) acpCatalog?.refresh()
                    }
                },
                resolveClientDefaultDirectory = { client -> resolveAcpDefaultDirectory(client.environmentId) },
            )
        }
    }
    override val acpCatalog get() = lazyAcpCatalog.value
    override val newAcpSession get() = lazyNewAcpSession.value

    private val lazySchedules = lazy {
        schedules?.takeUnless { closed.value }?.let { port ->
            createSchedulesCatalogViewModel(
                commands, port,
                onOpenSession = { id -> commands.launch { openSession(id) } },
                onOpenAgent = { id -> commands.launch { openAgent(id) } },
                onOpenAcpSession = { id -> commands.launch { openAcpSession(id) } },
            ).also { catalog ->
                catalog.setFocus(navigation.value.scheduleFocus())
                commands.launch {
                    navigation.map { it.scheduleFocus() }.distinctUntilChanged()
                        .collect(catalog::setFocus)
                }
            }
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
        val business = acpBusiness ?: return@withLock null
        val current = mutableNavigation.value
        val index = current.tabs.indexOfFirst { it is ApplicationTab.AcpSession && it.tab.sessionId == sessionId }
        if (index >= 0) {
            mutableNavigation.value = current.copy(selection = ApplicationTabSelection.SelectedTab(index))
            return@withLock (current.tabs[index] as ApplicationTab.AcpSession).tab
        }
        val opened = createAcpSessionTabViewModel(commands, business, sessionId)
        mutableNavigation.value = current.copy(
            tabs = current.tabs + ApplicationTab.AcpSession(opened),
            selection = ApplicationTabSelection.SelectedTab(current.tabs.size),
        )
        opened
    }

    override suspend fun openNewAcpSession(): Unit = selectNewAcpSession(null, null)

    private suspend fun selectNewAcpSession(environmentName: String?, cwd: String?): Unit = commandMutex.withLock {
        ensureOpen()
        val draft = newAcpSession ?: return@withLock
        if (environmentName != null && cwd != null) draft.openInDirectory(environmentName, cwd)
        else if (!draft.state.value.loading) draft.refresh()
        mutableNavigation.value = mutableNavigation.value.copy(selection = ApplicationTabSelection.NewAcpSession)
    }

    private suspend fun selectNewAcpSessionForClient(clientConfigId: String, cwd: String?): Unit = commandMutex.withLock {
        ensureOpen()
        val draft = newAcpSession ?: return@withLock
        draft.openForClient(clientConfigId, cwd)
        mutableNavigation.value = mutableNavigation.value.copy(selection = ApplicationTabSelection.NewAcpSession)
    }

    private fun acpEnvironmentId(environment: AcpEnvironmentSummary): String? =
        newSession.environments.value.singleOrNull {
            it.displayName == environment.environmentName && it.status == EnvironmentStatus.Online
        }?.environmentId?.value

    private suspend fun resolveAcpDefaultDirectory(environment: AcpEnvironmentSummary): String? =
        acpEnvironmentId(environment)?.let { resolveAcpDefaultDirectory(it) }

    private fun acpInitialDirectory(environmentId: String): String {
        val workspace = newSession.workspace?.value
        val builtInDirectory = if (workspace != null) workspace.directory.takeIf { workspace.environmentId == environmentId }
        else newSession.settings.value.cwd.takeIf { newSession.environmentId.value == environmentId }
        return builtInDirectory?.takeIf(String::isNotBlank) ?: "~"
    }

    private suspend fun resolveAcpDefaultDirectory(environmentId: String): String? {
        val initialDirectory = acpInitialDirectory(environmentId)
        if (initialDirectory != "~") return initialDirectory
        // Resolve home on the selected daemon, not on the client or the built-in draft's daemon.
        return createDirectoryPicker("~", environmentId).use { picker ->
            val loaded = picker.state.first { it.loadState !is DirectoryPickerLoadState.Loading }.loadState
            (loaded as? DirectoryPickerLoadState.Ready)?.directory
        }
    }

    override suspend fun openNewAcpWorkingDirectoryPopup(): ApplicationPopupState.WorkingDirectory? = commandMutex.withLock {
        ensureOpen()
        val navigation = mutableNavigation.value
        if (navigation.selection != ApplicationTabSelection.NewAcpSession) return@withLock null
        val draft = newAcpSession ?: return@withLock null
        val opening = draft.state.value
        if (opening.loading || opening.submitting) return@withLock null
        val openingClient = opening.selectedClient
        val targets = if (opening.clients.isNotEmpty()) {
            opening.clients.map { client ->
                val label = "ACP Client: ${client.name}" + if (client.online) " · Online" else ""
                val choice = EnvironmentDescriptor(
                    EnvironmentId(client.id), label, OsPlatform.Linux, "",
                    EnvironmentCapabilities(), if (client.online) EnvironmentStatus.Online else EnvironmentStatus.Offline,
                )
                choice to client.environmentId
            }
        } else {
            opening.environments.mapNotNull { environment ->
                val id = acpEnvironmentId(environment) ?: return@mapNotNull null
                newSession.environments.value.firstOrNull { it.environmentId.value == id && it.status == EnvironmentStatus.Online }
                    ?.let { it to id }
            }.distinctBy { it.second }
        }
        val currentKey = openingClient?.id ?: opening.environment?.let(::acpEnvironmentId)
        val initial = targets.firstOrNull { (choice, _) ->
            choice.environmentId.value == currentKey && choice.status == EnvironmentStatus.Online
        } ?: targets.firstOrNull { it.first.status == EnvironmentStatus.Online }
            ?: targets.firstOrNull() ?: return@withLock null
        val initialKey = initial.first.environmentId.value
        val initialDirectory = opening.cwd.takeIf { initialKey == currentKey && it.isNotBlank() }
            ?: acpInitialDirectory(initial.second)
        // The picker keys configured clients by profile ID, even when two share a daemon.
        // Filesystem requests always use the actual daemon ID.
        val daemonIds = targets.associate { (choice, id) -> choice.environmentId.value to id }
        lateinit var popup: ApplicationPopupState.WorkingDirectory
        popup = ApplicationPopupState.WorkingDirectory(createWorkspaceDirectoryViewModel(
            initialEnvironmentId = initialKey,
            initialDirectory = initialDirectory,
            environments = MutableStateFlow(targets.map { it.first }),
            canChangeEnvironment = true,
            createPicker = { path, key ->
                val daemonId = daemonIds.getValue(key)
                createDirectoryPicker(if (path == "~") acpInitialDirectory(daemonId) else path, daemonId)
            },
        ) { key, cwd ->
            commandMutex.withLock confirm@{
                val current = draft.state.value
                val currentClient = current.selectedClient
                val sameTarget = currentClient?.id == openingClient?.id &&
                    currentClient?.environmentId == openingClient?.environmentId &&
                    current.environment == opening.environment
                if (mutablePopup.value !== popup || mutableNavigation.value !== navigation) return@confirm
                check(sameTarget && (opening.cwd.isBlank() || current.cwd == opening.cwd) &&
                    !current.loading && !current.submitting) { "The workspace changed. Open the picker again." }
                val daemonId = daemonIds.getValue(key)
                if (opening.clients.isNotEmpty()) {
                    val client = checkNotNull(current.clients.find { it.id == key && it.environmentId == daemonId && it.online }) {
                        "The selected ACP client is no longer online."
                    }
                    draft.selectClient(client)
                    draft.setWorkingDirectory(cwd)
                } else {
                    val environment = checkNotNull(current.environments.firstOrNull {
                        current.clients.isEmpty() && acpEnvironmentId(it) == daemonId
                    }) { "The selected environment is no longer available for ACP." }
                    draft.selectEnvironment(environment, cwd)
                }
            }
        })
        installPopup(popup)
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

    override suspend fun selectNewSession(): Unit = commandMutex.withLock {
        ensureOpen()
        mutableNavigation.value = mutableNavigation.value.copy(selection = ApplicationTabSelection.NewSession)
    }

    override suspend fun selectNewSessionInDirectory(cwd: String): Unit = commandMutex.withLock {
        ensureOpen()
        newSession.updateWorkingDirectory(cwd)
        mutableNavigation.value = mutableNavigation.value.copy(selection = ApplicationTabSelection.NewSession)
    }

    override suspend fun selectNewSessionInDirectory(cwd: String, environmentId: String): Unit = commandMutex.withLock {
        ensureOpen()
        newSession.updateEnvironmentAndDirectory(environmentId, cwd)
        mutableNavigation.value = mutableNavigation.value.copy(selection = ApplicationTabSelection.NewSession)
    }

    override suspend fun selectNewSessionInEnvironment(environmentId: String): Unit = commandMutex.withLock {
        ensureOpen()
        newSession.selectEnvironment(environmentId)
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
        refreshAcpCatalog()
        true
    }

    private fun refreshAcpCatalog() {
        if (lazyAcpCatalog.isInitialized()) acpCatalog?.refresh()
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

    private suspend fun deleteSession(rootAgentId: AgentId): Boolean = commandMutex.withLock {
        ensureOpen()
        deleteSessionLocked(rootAgentId)
    }

    override suspend fun submitNewSession(expectedRevision: Long): PersistedSessionViewModel? {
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
                selectOpened(persisted)
                persisted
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
                refreshAcpCatalog()
            }
        })
        popup = ApplicationPopupState.RenameSession(object : RenameSessionPopupViewModel, SessionRenameViewModel by child {
            override val target: PersistedSessionViewModel? = null
        })
        installAcpPopup(popup, target)
    }

    override suspend fun openDeleteAcpSessionPopup(
        target: AcpSessionTabViewModel,
    ): ApplicationPopupState.DeleteAcpSession? = commandMutex.withLock {
        ensureOpen()
        val business = acpBusiness ?: return@withLock null
        if (!ownsAcpTab(target)) return@withLock null
        val summary = target.state.value.session ?: return@withLock null
        if (summary.state is AcpSessionStateValue.Running) return@withLock null
        lateinit var popup: ApplicationPopupState.DeleteAcpSession
        val child = ApplicationAcpSessionDelete(target.sessionId, summary.title.takeUnless { it.isBlank() }) {
            commandMutex.withLock confirm@{
                ensureOpen()
                if (mutablePopup.value !== popup || !ownsAcpTab(target)) return@confirm false
                val state = target.state.value.session?.state ?: return@confirm false
                if (state is AcpSessionStateValue.Running || !business.deleteSession(target.sessionId)) return@confirm false
                closeAcpTabLocked { it === target }
                refreshAcpCatalog()
                true
            }
        }
        popup = ApplicationPopupState.DeleteAcpSession(child)
        installAcpPopup(popup, target)
    }

    private fun <T : ApplicationPopupState.Open> installAcpPopup(popup: T, target: AcpSessionTabViewModel): T {
        acpPopupOwner = popup to target
        return installPopup(popup)
    }

    override suspend fun openDeleteSessionPopup(
        rootAgentId: AgentId,
    ): ApplicationPopupState.DeleteSession = commandMutex.withLock {
        ensureOpen()
        val target = mutableNavigation.value.builtInTabs
            .filterIsInstance<PersistedSessionViewModel>()
            .firstOrNull { child -> child.rootAgentId == rootAgentId }
        installDeleteSessionPopup(rootAgentId, target?.name?.value, ::deleteSession)
    }

    override suspend fun openDeleteSessionPopup(
        target: PersistedSessionViewModel,
    ): ApplicationPopupState.DeleteSession? = commandMutex.withLock {
        ensureOpen()
        if (navigation.value.builtInTabs.none { it === target }) return@withLock null
        installDeleteSessionPopup(target.rootAgentId, target.name.value) { rootAgentId ->
            commandMutex.withLock confirm@{
                ensureOpen()
                if (navigation.value.builtInTabs.none { it === target }) return@confirm false
                deleteSessionLocked(rootAgentId)
            }
        }
    }

    private fun installDeleteSessionPopup(
        rootAgentId: AgentId, name: String?, delete: suspend (AgentId) -> Boolean,
    ): ApplicationPopupState.DeleteSession =
        installPopup(
            ApplicationPopupState.DeleteSession(
                createSessionDeleteViewModel(
                    rootAgentId = rootAgentId,
                    name = name,
                    dependencies = SessionDeleteDependencies(delete),
                ),
            ),
        )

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
            createWorkspaceDirectoryViewModel(
                initialEnvironmentId = envId,
                initialDirectory = initialCwd,
                environments = newSession.environments,
                canChangeEnvironment = true,
                createPicker = createDirectoryPicker,
            ) { environmentId, cwd ->
                // In-memory/test callers can be unbound. Cloud changes are always paired.
                if (environmentId.isEmpty()) newSession.updateWorkingDirectory(cwd)
                else {
                    newSession.updateEnvironmentAndDirectory(environmentId, cwd)
                    newSession.workspace?.value?.let { committed ->
                        check(committed.environmentId == environmentId && committed.directory == cwd) {
                            "The selected workspace is no longer available."
                        }
                    }
                }
            }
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
            is ApplicationPopupState.DeleteSession, is ApplicationPopupState.DeleteAcpSession -> false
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
            ApplicationTabSelection.NewSession, ApplicationTabSelection.NewAcpSession -> selected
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
        if (lazyAcpCatalog.isInitialized()) acpCatalog?.close()
        if (lazyNewAcpSession.isInitialized()) newAcpSession?.close()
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
            is ApplicationPopupState.DeleteAcpSession -> popup.viewModel.close()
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

private fun ApplicationNavigationState.scheduleFocus(): ScheduleCatalogFocus? =
    when (val selected = selectedApplicationTab) {
        is ApplicationTab.BuiltInAgent -> selectedRootAgentId?.let { rootAgentId ->
            ScheduleCatalogFocus(ScheduleSessionKey.BuiltIn(rootAgentId), ScheduleTarget.BuiltInAgent(selected.tab.agentId))
        }
        is ApplicationTab.AcpSession -> {
            val sessionId = selected.tab.sessionId
            ScheduleCatalogFocus(ScheduleSessionKey.Acp(sessionId), ScheduleTarget.AcpSession(sessionId))
        }
        null -> null
    }

private class ApplicationSessionRenameAdapter(
    override val target: PersistedSessionViewModel,
    private val child: SessionRenameViewModel = createSessionRenameViewModel(
        target.name.value,
        SessionRenameDependencies(target::rename),
    ),
) : RenameSessionPopupViewModel, SessionRenameViewModel by child

private class ApplicationAcpSessionDelete(
    override val sessionId: AcpSessionId,
    override val name: String?,
    private val deleteRecord: suspend () -> Boolean,
) : AcpSessionDeleteViewModel {
    override var isActive: Boolean = true
        private set

    override suspend fun delete(): Boolean {
        check(isActive) { "Delete ACP Session popup is closed." }
        return deleteRecord()
    }

    override fun close() {
        isActive = false
    }
}
