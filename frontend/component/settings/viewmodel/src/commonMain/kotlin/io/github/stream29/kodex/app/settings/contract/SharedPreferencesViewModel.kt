package io.github.stream29.kodex.app.settings.contract

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.pathpicker.contract.DirectoryPickerDependencies
import io.github.stream29.kodex.app.pathpicker.createDirectoryPickerViewModel
import io.github.stream29.kodex.app.workingdirectory.createWorkspaceDirectoryViewModel
import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.cli.settings.SettingsScope
import io.github.stream29.kodex.cli.settings.SettingsSectionId
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.models.LegacyRunnerRef
import io.github.stream29.kodex.rpc.models.LegacyTitleRef
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.requireSettingsDirectory
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

private const val StaleSettingsMessage = "Settings changed. Review the latest values and try again."
private const val DirectoryBrowsingUnavailableMessage = "Directory browsing is unavailable in this host."
private const val NoScopeEnvironmentsMessage = "No environments are available for this scope."
private const val DuplicateDirectoryMessage = "This directory is already listed."
private val SharedPreferencesLogger = KotlinLogging.logger {}

public actual val SharedPreferencesViewModel.activeFailureBannerScope: StateFlow<SettingsScope?>?
    get() = (this as? DefaultSharedPreferencesViewModel)?.activeFailureBannerScope

public actual fun createSharedPreferencesViewModel(
    dependencies: SharedPreferencesDependencies,
    ownerScope: CoroutineScope,
): SharedPreferencesViewModel = DefaultSharedPreferencesViewModel(dependencies, ownerScope)

private class CachedProjection(
    val input: SharedPreferenceProjectionInput,
    val pages: Map<SettingsScope, SharedPreferencesPage>,
)

private data class SharedPreferencesContext(
    val navigation: SettingsNavState,
    val caller: UserContext,
)

private class ActiveDirectoryPicker(
    val publicHandle: SharedDirectoryPicker,
    val scope: SettingsScope,
    val target: SharedDirectoryTarget,
    val caller: UserContext,
    val capturedPage: SharedPreferencesPage,
    val filteredEnvironments: MutableStateFlow<List<EnvironmentDescriptor>>,
    val pickerScope: CoroutineScope,
)

private class DefaultSharedPreferencesViewModel(
    private val dependencies: SharedPreferencesDependencies,
    private val ownerScope: CoroutineScope,
) : SharedPreferencesViewModel {
    private val hostFeedback: SharedPreferencesHostFeedback? = dependencies as? SharedPreferencesHostFeedback
    val activeFailureBannerScope: StateFlow<SettingsScope?>?
        get() = hostFeedback?.activeFailureBannerScope
    private val owner = Job(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    @Volatile
    private var cachedProjection: CachedProjection? = null
    @Volatile
    private var activeContext: SharedPreferencesContext? = null
    @Volatile
    private var activePicker: ActiveDirectoryPicker? = null
    private val mutable = MutableStateFlow(project(SharedPreferencesState(), dependencies.snapshots.value))
    override val state: StateFlow<SharedPreferencesState> = mutable.asStateFlow()

    init {
        owner.invokeOnCompletion {
            releaseActivePicker()
            mutable.value = SharedPreferencesState(closed = true)
            cachedProjection = null
        }
        scope.launch {
            combine(dependencies.snapshots, dependencies.providerCatalogs, dependencies.environments,
                dependencies.acpClients) { snapshot, _, _, _ -> snapshot }
                .collect { snapshot -> mutable.update { project(it, snapshot) } }
        }
    }

    private fun project(
        state: SharedPreferencesState,
        snapshot: SharedSettingsSnapshot,
    ): SharedPreferencesState {
        if (state.closed) return state
        val input = dependencies.projectionInput(state, snapshot)
        val cached = cachedProjection
        val matched = cached?.takeIf { it.input == input }
        val pages = matched?.pages ?: input.buildPages()
        val sameReference = pages === state.pages
        val samePages = sameReference || pages == state.pages
        val resolvedPages = if (samePages) state.pages else pages
        if (matched == null || matched.pages !== resolvedPages) {
            cachedProjection = CachedProjection(input, resolvedPages)
            if (!owner.isActive) cachedProjection = null
        }
        return if (samePages) state else state.copy(pages = resolvedPages)
    }

    private fun currentLivePage(
        current: SharedPreferencesState,
        page: SharedPreferencesPage,
    ): SharedPreferencesPage? {
        val livePage = current.pages[page.layer.scope]
        if (livePage == page) return livePage
        report(StaleSettingsMessage)
        return null
    }

    override fun setContext(navigation: SettingsNavState, caller: UserContext) {
        val next = SharedPreferencesContext(navigation, caller)
        activeContext = next
        val currentPicker = activePicker ?: return
        val allowed = navigation.section == SettingsSectionId.SharedSettings &&
            navigation.scope == currentPicker.scope &&
            caller == currentPicker.caller &&
            (currentPicker.scope == SettingsScope.User || caller.role.canManageTenant)
        if (!allowed) dismissDirectoryPicker(currentPicker.publicHandle)
    }

    override fun select(page: SharedPreferencesPage, fieldKey: String, optionKey: String) {
        if (fieldKey == DefaultWorkspaceFieldKey || fieldKey == DefaultRunnerFieldKey || fieldKey == SessionTitleFieldKey) {
            return
        }
        val field = page.choiceField(fieldKey) ?: return
        if (field.selectedKey == optionKey) return
        val option = field.options.find { it.key == optionKey } ?: return
        if (!option.enabled) return
        val current = state.value
        if (current.closed || current.saving || !owner.isActive) return
        val livePage = currentLivePage(current, page) ?: return
        val patch = livePage.selectPatch(fieldKey, optionKey) ?: return
        submit(livePage, livePage.layer.copy(patch = patch))
    }

    override fun selectDefaultWorkspace(page: SharedPreferencesPage, choice: SettingChoice<AgentCwd>) {
        val current = state.value
        if (current.closed || current.saving || !owner.isActive) return
        val liveContext = activeContext
        if (page.layer.scope == SettingsScope.Tenant && liveContext != null && !liveContext.caller.role.canManageTenant) {
            report(StaleSettingsMessage)
            return
        }
        val nextChoice: SettingChoice<AgentCwd> = when (choice) {
            SettingChoice.Default -> SettingChoice.Default
            SettingChoice.Unset -> SettingChoice.Unset
            is SettingChoice.Set -> {
                val validated = try {
                    requireSettingsDirectory(choice.value)
                } catch (_: IllegalArgumentException) {
                    report("Enter a valid directory path.")
                    return
                }
                val visibleOnline = dependencies.environments.value.visibleForSettings(page.layer.scope).any {
                    it.environmentId.value == validated.environmentId && it.status == EnvironmentStatus.Online
                }
                if (!visibleOnline) {
                    report(StaleSettingsMessage)
                    return
                }
                SettingChoice.Set(validated)
            }
        }
        val livePage = currentLivePage(current, page) ?: return
        if (livePage.layer.patch.defaultWorkspace == nextChoice) return
        submit(livePage, livePage.layer.copy(patch = livePage.layer.patch.copy(defaultWorkspace = nextChoice)))
    }

    override fun selectDefaultRunner(page: SharedPreferencesPage, choice: SettingChoice<LlmConfig>) {
        val current = state.value
        if (current.closed || current.saving || !owner.isActive) return
        val livePage = currentLivePage(current, page) ?: return
        val recorded = choice.toRecorded<LlmConfig, LegacyRunnerRef>()
        if (livePage.layer.patch.defaultRunner == recorded) return
        if (choice is SettingChoice.Set && !isSelectableRunner(livePage, choice.value)) {
            report(StaleSettingsMessage)
            return
        }
        submit(livePage, livePage.layer.copy(patch = livePage.layer.patch.copy(defaultRunner = recorded)))
    }

    override fun selectSessionTitle(page: SharedPreferencesPage, choice: SettingChoice<LlmConfig.Structured>) {
        val current = state.value
        if (current.closed || current.saving || !owner.isActive) return
        val livePage = currentLivePage(current, page) ?: return
        val recorded = choice.toRecorded<LlmConfig.Structured, LegacyTitleRef>()
        if (livePage.layer.patch.sessionTitle == recorded) return
        if (choice is SettingChoice.Set && !isSelectableStructured(livePage.layer.scope, choice.value)) {
            report(StaleSettingsMessage)
            return
        }
        submit(livePage, livePage.layer.copy(patch = livePage.layer.patch.copy(sessionTitle = recorded)))
    }

    private fun isSelectableRunner(livePage: SharedPreferencesPage, config: LlmConfig): Boolean = when (config) {
        is LlmConfig.Structured -> isSelectableStructured(livePage.layer.scope, config)
        is LlmConfig.Acp -> {
            val expectedClient = livePage.cascadeField(DefaultRunnerFieldKey)?.acpClients
                ?.firstOrNull { it.id == config.clientConfigId } ?: return false
            val liveClient = dependencies.visibleAcpClientFor(config.clientConfigId, livePage.layer.scope) ?: return false
            liveClient == expectedClient
        }
    }

    private fun isSelectableStructured(scope: SettingsScope, config: LlmConfig.Structured): Boolean =
        dependencies.visibleLlmCatalogsFor(scope).llmProviderFor(config.providerId)?.accepts(config) == true

    private fun <C : Any, L : Any> SettingChoice<C>.toRecorded(): SettingChoice<Recorded<C, L>> = when (this) {
        SettingChoice.Default -> SettingChoice.Default
        SettingChoice.Unset -> SettingChoice.Unset
        is SettingChoice.Set -> SettingChoice.Set(Recorded.Current(value))
    }

    override fun resetOverrides(page: SharedPreferencesPage) {
        if (page.layer.scope == SettingsScope.User) {
            submit(page, page.layer.copy(patch = SharedSettingsPatch(), rejected = emptyList()))
        }
    }

    override fun openDirectoryPicker(
        page: SharedPreferencesPage,
        target: SharedDirectoryTarget,
        caller: UserContext,
    ) {
        val current = state.value
        if (current.closed || current.saving || !owner.isActive) return
        val targetScope = page.layer.scope
        if (targetScope == SettingsScope.Tenant && !caller.role.canManageTenant) return
        val liveContext = activeContext
        if (liveContext != null && (
                liveContext.caller != caller ||
                    liveContext.navigation.section != SettingsSectionId.SharedSettings ||
                    liveContext.navigation.scope != targetScope
            )
        ) {
            return
        }
        val livePage = currentLivePage(current, page) ?: return
        val initialInventory = dependencies.environments.value.visibleForSettings(targetScope)
        val firstOnline = initialInventory.firstOrNull { it.status == EnvironmentStatus.Online }
        val existingWorkspace = if (target == SharedDirectoryTarget.DefaultWorkspace) {
            (livePage.layer.patch.defaultWorkspace as? SettingChoice.Set)?.value
        } else null
        val initialEnvironmentId = existingWorkspace?.environmentId
            ?: firstOnline?.environmentId?.value
            ?: initialInventory.firstOrNull()?.environmentId?.value
            ?: run {
                report(NoScopeEnvironmentsMessage)
                return
            }
        val initialDirectory = existingWorkspace?.path ?: "~"
        val initialBrowser = dependencies.createDirectoryBrowser(initialEnvironmentId, initialDirectory) ?: run {
            report(DirectoryBrowsingUnavailableMessage)
            return
        }
        val pickerScope = scope.supervisorChildScope()
        val filteredEnvironments = MutableStateFlow(initialInventory)
        lateinit var active: ActiveDirectoryPicker
        val workspaceViewModel = try {
            var usedInitialBrowser = false
            createWorkspaceDirectoryViewModel(
                initialEnvironmentId = initialEnvironmentId,
                initialDirectory = initialDirectory,
                environments = filteredEnvironments.asStateFlow(),
                canChangeEnvironment = true,
                createPicker = { path, envId ->
                    val browser = if (!usedInitialBrowser && envId == initialEnvironmentId && path == initialDirectory) {
                        usedInitialBrowser = true
                        initialBrowser
                    } else {
                        dependencies.createDirectoryBrowser(envId, path)
                            ?: error(DirectoryBrowsingUnavailableMessage)
                    }
                    val label = filteredEnvironments.value
                        .firstOrNull { it.environmentId.value == envId }
                        ?.displayName
                        ?.takeIf(String::isNotBlank)
                    val deps = object : DirectoryPickerDependencies {
                        override val browser = browser
                    }
                    createDirectoryPickerViewModel(
                        initialDirectory = path,
                        dependencies = deps,
                        ownerScope = pickerScope,
                        environmentId = envId,
                        environmentLabel = label,
                        recentDirectories = null,
                    )
                },
                recentDirectories = null,
                onSelect = { chosenEnvironmentId, chosenDirectory ->
                    handlePickerSelection(active, chosenEnvironmentId, chosenDirectory)
                },
            )
        } catch (cancelled: CancellationException) {
            pickerScope.cancel()
            throw cancelled
        } catch (failure: Exception) {
            pickerScope.cancel()
            report(failure.settingsDiagnostic("Could not open directory picker"))
            return
        }
        pickerScope.launch {
            dependencies.environments.collect { inventory ->
                filteredEnvironments.value = inventory.visibleForSettings(targetScope)
            }
        }
        val publicHandle = SharedDirectoryPicker(targetScope, target, workspaceViewModel)
        active = ActiveDirectoryPicker(
            publicHandle = publicHandle,
            scope = targetScope,
            target = target,
            caller = caller,
            capturedPage = livePage,
            filteredEnvironments = filteredEnvironments,
            pickerScope = pickerScope,
        )
        val previous = activePicker
        activePicker = active
        var installed = false
        mutable.update { latest ->
            if (latest.closed || !owner.isActive) {
                installed = false
                latest
            } else {
                installed = true
                latest.copy(activeDirectoryPicker = publicHandle, error = null)
            }
        }
        if (!installed) {
            if (activePicker === active) activePicker = null
            pickerScope.cancel()
            workspaceViewModel.close()
        }
        if (previous != null && previous !== active) {
            previous.pickerScope.cancel()
            previous.publicHandle.viewModel.close()
        }
    }

    private fun handlePickerSelection(
        handle: ActiveDirectoryPicker,
        chosenEnvironmentId: String,
        chosenDirectory: String,
    ) {
        if (activePicker !== handle) return
        val current = state.value
        if (current.closed || current.saving || !owner.isActive) {
            dismissDirectoryPicker(handle.publicHandle)
            return
        }
        val liveContext = activeContext
        if (liveContext != null && (
                liveContext.caller != handle.caller ||
                    liveContext.navigation.section != SettingsSectionId.SharedSettings ||
                    liveContext.navigation.scope != handle.scope
            )
        ) {
            dismissDirectoryPicker(handle.publicHandle)
            return
        }
        if (handle.scope == SettingsScope.Tenant && !handle.caller.role.canManageTenant) {
            dismissDirectoryPicker(handle.publicHandle)
            return
        }
        val livePage = current.pages[handle.scope]
        if (livePage == null || livePage.layer != handle.capturedPage.layer) {
            dismissDirectoryPicker(handle.publicHandle)
            report(StaleSettingsMessage)
            return
        }
        val latestFiltered = dependencies.environments.value.visibleForSettings(handle.scope)
        handle.filteredEnvironments.value = latestFiltered
        if (!latestFiltered.any { it.environmentId.value == chosenEnvironmentId && it.status == EnvironmentStatus.Online }) {
            error("The selected environment is no longer available for this scope.")
        }
        val candidate = requireSettingsDirectory(AgentCwd(chosenEnvironmentId, chosenDirectory))
        val change = when (handle.target) {
            SharedDirectoryTarget.ContextDirectory -> {
                if (candidate in livePage.layer.directories) {
                    throw IllegalArgumentException(DuplicateDirectoryMessage)
                }
                livePage.layer.copy(directories = livePage.layer.directories + candidate)
            }
            SharedDirectoryTarget.DefaultWorkspace -> {
                val nextChoice = SettingChoice.Set(candidate)
                if (livePage.layer.patch.defaultWorkspace == nextChoice) {
                    dismissDirectoryPicker(handle.publicHandle)
                    return
                }
                livePage.layer.copy(patch = livePage.layer.patch.copy(defaultWorkspace = nextChoice))
            }
        }
        val admitted = submit(
            page = livePage,
            change = change,
            requireExactPage = false,
            onAdmitted = { dismissDirectoryPicker(handle.publicHandle) },
        )
        if (!admitted && activePicker === handle) {
            dismissDirectoryPicker(handle.publicHandle)
            if (!state.value.closed && !state.value.saving) report(StaleSettingsMessage)
        }
    }

    override fun dismissDirectoryPicker(expected: SharedDirectoryPicker): Boolean {
        val current = activePicker ?: return false
        if (current.publicHandle !== expected) return false
        activePicker = null
        mutable.update { state ->
            if (state.activeDirectoryPicker === expected) state.copy(activeDirectoryPicker = null) else state
        }
        current.pickerScope.cancel()
        current.publicHandle.viewModel.close()
        return true
    }

    override fun dismissActiveDirectoryPicker(): Boolean {
        val current = activePicker ?: return false
        return dismissDirectoryPicker(current.publicHandle)
    }

    private fun releaseActivePicker() {
        val current = activePicker ?: return
        activePicker = null
        current.pickerScope.cancel()
        current.publicHandle.viewModel.close()
    }

    override fun removeDirectory(page: SharedPreferencesPage, directory: AgentCwd) {
        if (directory !in page.layer.directories) return
        submit(page, page.layer.copy(directories = page.layer.directories - directory))
    }

    override fun acceptDirectory(page: SharedPreferencesPage, directory: AgentCwd, accepted: Boolean) {
        if (page.layer.scope != SettingsScope.User || directory !in page.inheritedDirectories) return
        val rejected = page.layer.rejected
        if (accepted == (directory !in rejected)) return
        val nextRejected = if (accepted) rejected - directory else rejected + directory
        submit(page, page.layer.copy(rejected = nextRejected))
    }

    private fun report(message: String) {
        mutable.update { if (it.closed) it else it.copy(error = message) }
    }

    override fun refresh() {
        submit(null, null)
    }

    private fun submit(
        page: SharedPreferencesPage?,
        change: SharedPreferencesLayer?,
        requireExactPage: Boolean = true,
        onAdmitted: (() -> Unit)? = null,
    ): Boolean {
        val current = state.value
        if (current.closed || current.saving || !owner.isActive) return false
        if (page != null) {
            if (page.layer == change) return false
            val livePage = if (requireExactPage) {
                currentLivePage(current, page)
            } else {
                current.pages[page.layer.scope]?.takeIf { it.layer == page.layer } ?: run {
                    report(StaleSettingsMessage)
                    null
                }
            }
            if (livePage == null) return false
        }
        val feedback = hostFeedback?.capture(this, change?.scope)
        if (!mutable.compareAndSet(current, current.copy(saving = true, error = null))) return false
        if (onAdmitted != null) onAdmitted() else dismissActiveDirectoryPicker()
        feedback?.accepted()
        if (change == null) {
            launchRefresh()
        } else {
            launchWrite(change, feedback = feedback)
        }
        return true
    }

    private fun launchRefresh() {
        scope.launch {
            try {
                val latest = dependencies.read()
                ensureActive()
                mutable.update { state ->
                    if (state.closed) state else project(state, latest).copy(error = null)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ensureActive()
                report(failure.settingsDiagnostic("Could not refresh shared settings"))
            } finally {
                mutable.update { if (it.closed) it else it.copy(saving = false) }
            }
        }
    }

    private fun launchWrite(
        change: SharedPreferencesLayer,
        feedback: SharedPreferencesOperationFeedback?,
    ) {
        ownerScope.launch {
            try {
                val receipt = try {
                    dependencies.compareAndSet(change)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    ensureActive()
                    reportWriteFailure(feedback, "Could not confirm the change", failure)
                    return@launch
                }
                ensureActive()
                if (receipt != null) {
                    try {
                        mutable.update { state ->
                            if (state.closed) state else project(state, receipt).copy(error = null)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (projectionFailure: Exception) {
                        reportWriteFailure(
                            feedback,
                            "Could not update shared settings display",
                            IllegalStateException(
                                "Saved shared settings, but the display could not be updated",
                                projectionFailure,
                            ),
                        )
                    }
                } else {
                    val latest = try {
                        dependencies.read()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (readFailure: Exception) {
                        ensureActive()
                        reportWriteFailure(
                            feedback,
                            "Could not reload shared settings after conflict",
                            IllegalStateException(
                                "Settings changed before this edit was saved, and the latest values could not be reloaded",
                                readFailure,
                            ),
                        )
                        return@launch
                    }
                    ensureActive()
                    try {
                        mutable.update { state ->
                            if (state.closed) state else project(state, latest).copy(error = null)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (projectionFailure: Exception) {
                        reportWriteFailure(
                            feedback,
                            "Could not update shared settings display",
                            IllegalStateException(
                                "Settings changed before this edit was saved, and the display could not be updated",
                                projectionFailure,
                            ),
                        )
                        return@launch
                    }
                    val conflictOperation = when (change.scope) {
                        SettingsScope.User -> "Personal shared settings changed"
                        SettingsScope.Tenant -> "Tenant shared settings changed"
                    }
                    reportWriteFailure(feedback, conflictOperation, null)
                }
            } finally {
                mutable.update { if (it.closed) it else it.copy(saving = false) }
            }
        }
    }

    private fun reportWriteFailure(
        feedback: SharedPreferencesOperationFeedback?,
        operation: String,
        error: Throwable?,
    ) {
        if (feedback != null) {
            feedback.failed(operation, error)
            return
        }
        val message = error?.settingsDiagnostic(operation) ?: StaleSettingsMessage
        var reportedInline = false
        mutable.update { current ->
            if (current.closed) {
                reportedInline = false
                current
            } else {
                reportedInline = true
                current.copy(error = message)
            }
        }
        if (!reportedInline) {
            if (error != null) SharedPreferencesLogger.error(error) { message }
            else SharedPreferencesLogger.warn { "$operation. Review the latest values and try again." }
        }
    }

    override fun close() {
        releaseActivePicker()
        mutable.value = SharedPreferencesState(closed = true)
        owner.cancel()
        cachedProjection = null
    }
}
