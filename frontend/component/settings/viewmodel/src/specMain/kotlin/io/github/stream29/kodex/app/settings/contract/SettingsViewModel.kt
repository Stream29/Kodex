package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import kotlinx.coroutines.flow.StateFlow

public data class SettingsIdentity(
    public val userId: UserId,
    public val username: String,
    public val email: String?,
    public val displayName: String,
    public val tenantId: TenantId,
    public val tenantName: String,
    public val role: TenantRole,
) {
    override fun toString(): String =
        "SettingsIdentity(userId=$userId, hasUsername=${username.isNotEmpty()}, hasEmail=${email != null}, " +
            "hasDisplayName=${displayName.isNotEmpty()}, tenantId=$tenantId, hasTenantName=${tenantName.isNotEmpty()}, role=$role)"
}

public interface SettingsViewModel : AutoCloseable {
    public val identity: StateFlow<SettingsIdentity>
    public val navigation: StateFlow<SettingsNavState>
    public val global: GlobalSettingsViewModel
    public val governance: GovernanceViewModel
    public val shared: SharedPreferencesViewModel
    public val access: AccessSettingsViewModel
    public fun navigate(state: SettingsNavState): Unit
    override fun close(): Unit
}

/** A panel owns its captured editor independently of the global Settings popup. */
public interface SettingsViewModelFactory {
    public val identity: StateFlow<SettingsIdentity>
    public fun create(initialPage: SettingsNavState): SettingsViewModel
    public fun createSessionEditor(
        tab: AgentTabViewModel, agent: AgentViewModel, isCurrent: () -> Boolean,
    ): SessionSettingsViewModel
}
