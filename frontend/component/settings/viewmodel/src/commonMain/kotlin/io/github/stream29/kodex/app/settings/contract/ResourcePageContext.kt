package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.cli.settings.SettingsScope
import io.github.stream29.kodex.cli.settings.SettingsSectionId
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canWriteBy
import io.github.stream29.kodex.identity.isDownwardClosedReference

/** The selected collection is narrower than the reference pool available to its editors. */
internal data class ResourcePageContext(val nav: SettingsNavState, val user: UserContext?) {
    val tab = nav.resourcesTab.takeIf { nav.section == SettingsSectionId.Resources }
    val owner: ResourceOwner? = user?.let {
        when (nav.scope) {
            SettingsScope.User -> ResourceOwner.User(it.userId, it.tenantId)
            SettingsScope.Tenant -> ResourceOwner.Tenant(it.tenantId)
        }
    }
    val writeScope = if (owner == null || user == null || !owner.canWriteBy(user)) null else when (nav.scope) {
        SettingsScope.User -> ResourceScope.User
        SettingsScope.Tenant -> ResourceScope.Tenant
    }

    fun owns(target: ResourceOwner?): Boolean = target != null && target == owner

    fun bindingTargets(environments: List<EnvironmentDescriptor>): List<EnvironmentDescriptor> =
        environments.filter { env ->
            val target = env.owner
            target != null && target != ResourceOwner.Platform && env.status != EnvironmentStatus.Revoked &&
                owner?.isDownwardClosedReference(target) == true
        }
}
