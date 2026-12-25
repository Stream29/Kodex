package io.github.stream29.kodex.app.environmentsettings

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.cli.settings.SettingsNavState
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSpec
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import kotlinx.coroutines.flow.StateFlow

/**
 * Host-owned read source, rename, revocation, and shell catalog capability for registered execution environments.
 * Closing the child releases only its local waiters/observations, never the shared Backend.
 */
public interface EnvironmentSettingsDependencies {
    /** Live inventory of registered daemon environments. */
    public val environments: StateFlow<List<EnvironmentDescriptor>>

    /**
     * Revoke registered daemon environment [environmentId].
     */
    public suspend fun revoke(environmentId: EnvironmentId, scope: ResourceScope): Boolean

    /**
     * Rename registered daemon environment [environmentId] to [displayName].
     */
    public suspend fun rename(environmentId: EnvironmentId, displayName: String, scope: ResourceScope): EnvironmentDescriptor

    /**
     * Generate a short-lived single-use onboarding command for a new remote daemon environment.
     */
    public suspend fun createConnectCommand(
        displayName: String?,
        foreground: Boolean,
        scope: ResourceScope,
    ): EnvironmentConnectCommand

    /** Fetch the current shell catalog for [environmentId]. */
    public suspend fun listShells(environmentId: EnvironmentId): EnvironmentShellCatalog =
        EnvironmentShellCatalog(
            environmentId = environmentId,
            osPlatform = environments.value.firstOrNull { it.environmentId == environmentId }?.osPlatform ?: OsPlatform.Linux,
        )

    /** Create or update a registered shell definition and return the refreshed catalog. */
    public suspend fun upsertShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog =
        error("Environment shell management is not configured.")

    /** Delete a registered shell definition and return the refreshed catalog. */
    public suspend fun deleteShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog =
        error("Environment shell management is not configured.")

    /** Trigger a live host shell probe on an online environment and return the refreshed catalog. */
    public suspend fun refreshShells(environmentId: EnvironmentId, scope: ResourceScope): EnvironmentShellCatalog =
        error("Environment shell refresh is not configured.")
}

public val EnvironmentShellCatalog.baseShellNames: List<String>
    get() = shells.mapNotNull { if (it.spec is EnvironmentShellSpec.Direct) it.name else null }

public data class EnvironmentShellDraft(
    public val name: String = "",
    public val base: String = "",
    public val script: String = "",
    public val description: String = "",
)

public sealed interface EnvironmentSettingsRoute {
    public data object Overview : EnvironmentSettingsRoute

    public data class Detail(
        public val environmentId: EnvironmentId,
        public val shellCatalog: EnvironmentShellCatalog? = null,
        public val loadingShells: Boolean = false,
        public val refreshingShells: Boolean = false,
        public val shellError: String? = null,
    ) : EnvironmentSettingsRoute
}

public sealed interface EnvironmentSettingsDialog {
    public data object Hidden : EnvironmentSettingsDialog

    public data class Editing(
        public val token: String,
        public val environmentId: EnvironmentId,
        public val displayName: String,
        public val saving: Boolean = false,
        public val error: String? = null,
    ) : EnvironmentSettingsDialog

    public data class Deleting(
        public val token: String,
        public val environment: EnvironmentDescriptor,
        public val deleting: Boolean = false,
        public val error: String? = null,
    ) : EnvironmentSettingsDialog

    public data class Connecting(
        public val token: String,
        public val displayName: String = "",
        public val foreground: Boolean = false,
        public val generating: Boolean = false,
        public val command: EnvironmentConnectCommand? = null,
        public val error: String? = null,
    ) : EnvironmentSettingsDialog

    public data class EditingShell(
        public val token: String,
        public val environment: EnvironmentDescriptor,
        public val catalog: EnvironmentShellCatalog,
        public val originalName: String? = null,
        public val draft: EnvironmentShellDraft = EnvironmentShellDraft(),
        public val saving: Boolean = false,
        public val error: String? = null,
    ) : EnvironmentSettingsDialog

    public data class DeletingShell(
        public val token: String,
        public val environment: EnvironmentDescriptor,
        public val catalog: EnvironmentShellCatalog,
        public val shell: EnvironmentShellDescriptor,
        public val deleting: Boolean = false,
        public val error: String? = null,
    ) : EnvironmentSettingsDialog
}

public data class EnvironmentSettingsState(
    public val canWrite: Boolean = false,
    public val environments: List<EnvironmentDescriptor> = emptyList(),
    public val route: EnvironmentSettingsRoute = EnvironmentSettingsRoute.Overview,
    public val returnFocusEnvironmentId: EnvironmentId? = null,
    public val dialog: EnvironmentSettingsDialog = EnvironmentSettingsDialog.Hidden,
    public val closed: Boolean = false,
)

/**
 * Execution environments for the selected Resources scope.
 *
 * Revoked environments are hidden from the visible inventory (`delete = revoke = remove`), while
 * [allEnvironments] preserves the raw read-only inventory (including `Revoked`) for cross-page
 * display resolution. Unknown and already-`Revoked` environments cannot be revoked or renamed.
 * Ordinary RPC errors report to the shared `operationFailure` authority; cancellation propagates.
 */
public interface EnvironmentSettingsViewModel : AutoCloseable {
    public fun setContext(nav: SettingsNavState, user: UserContext?)
    public val state: StateFlow<EnvironmentSettingsState>
    public val environments: StateFlow<List<EnvironmentDescriptor>>
    /** Raw read-only environment inventory including `Revoked` entries for historical name lookup. */
    public val allEnvironments: StateFlow<List<EnvironmentDescriptor>>

    public fun openDetail(environmentId: EnvironmentId): Unit
    public fun navigateToOverview(): Unit
    public fun handleEscape(): Boolean
    public fun edit(environmentId: EnvironmentId): Unit
    public fun updateDisplayName(token: String, displayName: String): Unit
    public fun save(token: String): Unit
    public fun requestDelete(environmentId: EnvironmentId): Unit
    public fun confirmDelete(token: String): Unit
    public fun connect(): Unit
    public fun updateConnectDisplayName(token: String, displayName: String): Unit
    public fun setConnectForeground(token: String, foreground: Boolean): Unit
    public fun generateConnectCommand(token: String): Unit
    public fun refreshShells(environmentId: EnvironmentId): Unit
    public fun addShell(environmentId: EnvironmentId): Unit
    public fun editShell(environmentId: EnvironmentId, shellName: String): Unit
    public fun updateShellDraft(token: String, transform: (EnvironmentShellDraft) -> EnvironmentShellDraft): Unit
    public fun saveShell(token: String): Unit
    public fun requestDeleteShell(environmentId: EnvironmentId, shellName: String): Unit
    public fun confirmDeleteShell(token: String): Unit
    public fun dismiss(token: String): Unit
    public fun hidePage()
    override fun close(): Unit
}
