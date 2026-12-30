package io.github.stream29.kodex.frontend.component.settings.viewmodel.settings

import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.identity.UserContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

public actual fun createSettingsViewModel(
    initialPage: SettingsNavState,
    identity: StateFlow<SettingsIdentity>,
    global: GlobalSettingsViewModel,
    governance: GovernanceViewModel,
    shared: SharedPreferencesViewModel,
    access: AccessSettingsViewModel,
    ownerScope: CoroutineScope,
    readProfileRole: (suspend (UserContext) -> UserContext)?,
): SettingsViewModel = SettingsViewModelImpl(
    initialPage, identity, global, governance, shared, access, ownerScope, readProfileRole,
)

private class SettingsViewModelImpl(
    initialPage: SettingsNavState,
    override val identity: StateFlow<SettingsIdentity>,
    override val global: GlobalSettingsViewModel,
    override val governance: GovernanceViewModel,
    override val shared: SharedPreferencesViewModel,
    override val access: AccessSettingsViewModel,
    private val ownerScope: CoroutineScope,
    private val readProfileRole: (suspend (UserContext) -> UserContext)?,
) : SettingsViewModel {
    private val current = MutableStateFlow(normalizeNavState(initialPage))
    override val navigation = current.asStateFlow()
    private val roleChecks = readProfileRole?.let { MutableStateFlow<ProfileRoleCheck>(ProfileRoleCheck.Checking()) }
    override val profileRoleCheck = roleChecks?.asStateFlow()
    private var roleRead: Job? = null
    private var closed = false
    private val observer = ownerScope.launch(start = CoroutineStart.UNDISPATCHED) {
        identity.map { UserContext(it.userId, it.tenantId, it.role) }.distinctUntilChanged().collect { user ->
            if (!closed) {
                access.hidePage()
                activate(current.value, user)
            }
        }
    }

    init {
        if (current.value.section == SettingsSectionId.Profile) startRoleRead()
    }

    private fun startRoleRead() {
        val read = readProfileRole ?: return
        val checks = checkNotNull(roleChecks)
        val checking = checks.value as? ProfileRoleCheck.Checking ?: return
        val caller = identity.value.let { UserContext(it.userId, it.tenantId, it.role) }
        val job = ownerScope.launch(start = CoroutineStart.LAZY) {
            val outcome = try {
                ProfileRoleCheck.Verified(read(caller))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                ProfileRoleCheck.Unavailable(failure.settingsDiagnostic("Could not verify role"))
            }
            if (!closed && isActive) checks.compareAndSet(checking, outcome)
        }
        roleRead = job
        job.start()
    }

    private fun endRoleRead() {
        roleChecks?.value = ProfileRoleCheck.Checking()
        roleRead?.cancel()
        roleRead = null
    }

    private fun activate(state: SettingsNavState, user: UserContext) {
        shared.setContext(state, user)
        global.providersSettings.setContext(state, user)
        global.environmentSettings.setContext(state, user)
        global.mcpSettings.setContext(state, user)
        if (state.section == SettingsSectionId.Profile) access.showPage(user, null)
        if (state.section == SettingsSectionId.Resources) when (state.resourcesTab) {
            ResourcesTab.Providers, ResourcesTab.Acp -> global.providersSettings.showPage()
            ResourcesTab.Environments -> if (state.scope == SettingsScope.User || user.role.canManageTenant) {
                access.showPage(user, managedEnvironmentProjection(global.environmentSettings.allEnvironments.value))
            }
            ResourcesTab.Mcp -> Unit
        }
    }

    override fun navigate(state: SettingsNavState) {
        val old = current.value
        val next = if (old.scope != state.scope) switchScope(old, state.scope) else normalizeNavState(state)
        if (closed || old == next) return
        val enteringProfile = old.section != next.section && next.section == SettingsSectionId.Profile
        if (old.section == SettingsSectionId.Profile && old.section != next.section) endRoleRead()
        if (old.section == SettingsSectionId.Profile) access.hidePage()
        if (old.section == SettingsSectionId.Resources) when (old.resourcesTab) {
            ResourcesTab.Providers, ResourcesTab.Acp -> global.providersSettings.hidePage()
            ResourcesTab.Environments -> {
                global.environmentSettings.hidePage()
                access.hidePage()
            }
            ResourcesTab.Mcp -> global.mcpSettings.hidePage()
        }
        global.dismissOperationFailure()
        val user = identity.value
        activate(next, UserContext(user.userId, user.tenantId, user.role))
        if (enteringProfile) roleChecks?.value = ProfileRoleCheck.Checking()
        current.value = next
        if (enteringProfile) startRoleRead()
    }

    override fun close() {
        if (closed) return
        closed = true
        endRoleRead()
        observer.cancel()
        try { access.close() } finally {
            try { global.close() } finally {
                try { governance.close() } finally { shared.close() }
            }
        }
    }
}
