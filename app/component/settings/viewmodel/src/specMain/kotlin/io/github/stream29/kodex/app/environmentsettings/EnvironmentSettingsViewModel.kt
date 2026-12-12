package io.github.stream29.kodex.app.environmentsettings

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.SetEnvironmentDefaultShellRequest
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.utils.shellclient.ShellKind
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
    public suspend fun revoke(environmentId: EnvironmentId): Boolean

    /**
     * Rename registered daemon environment [environmentId] to [displayName].
     */
    public suspend fun rename(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor

    /**
     * Generate a short-lived single-use onboarding command for a new remote daemon environment.
     */
    public suspend fun createConnectCommand(
        displayName: String?,
        foreground: Boolean,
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

    /** Set or clear the default shell override and return the refreshed catalog. */
    public suspend fun setDefaultShell(request: SetEnvironmentDefaultShellRequest): EnvironmentShellCatalog =
        error("Environment shell management is not configured.")

    /** Trigger a live host shell probe on an online environment and return the refreshed catalog. */
    public suspend fun refreshShells(environmentId: EnvironmentId): EnvironmentShellCatalog =
        error("Environment shell refresh is not configured.")
}

public enum class EnvironmentShellFormMode {
    Direct,
    Derived,
}

public enum class EnvironmentShellLoginChoice {
    Default,
    Login,
    NonLogin,
}

public data class EnvironmentShellDraft(
    public val name: String = "",
    public val mode: EnvironmentShellFormMode = EnvironmentShellFormMode.Direct,
    public val kind: ShellKind = ShellKind.Bash,
    public val executable: String = "",
    public val argsText: String = "",
    public val envText: String = "",
    public val login: EnvironmentShellLoginChoice = EnvironmentShellLoginChoice.Default,
    public val base: String = "",
    public val script: String = "",
    public val description: String = "",
)

public sealed interface EnvironmentSettingsDialog {
    public data object Hidden : EnvironmentSettingsDialog

    public data class Details(
        public val token: String,
        public val environment: EnvironmentDescriptor,
        public val shellCatalog: EnvironmentShellCatalog? = null,
        public val loadingShells: Boolean = false,
        public val refreshingShells: Boolean = false,
        public val updatingDefaultShell: Boolean = false,
        public val shellError: String? = null,
    ) : EnvironmentSettingsDialog

    public data class Editing(
        public val token: String,
        public val environment: EnvironmentDescriptor,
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
    public val environments: List<EnvironmentDescriptor> = emptyList(),
    public val dialog: EnvironmentSettingsDialog = EnvironmentSettingsDialog.Hidden,
    public val closed: Boolean = false,
)

/**
 * Settings management ViewModel for execution environments (`SettingsPage.Environments`).
 *
 * Revoked environments are hidden from the visible inventory (`delete = revoke = remove`).
 * Unknown and already-`Revoked` environments cannot be revoked or renamed.
 * Ordinary RPC errors report to the shared `operationFailure` authority; cancellation propagates.
 */
public interface EnvironmentSettingsViewModel : AutoCloseable {
    public val state: StateFlow<EnvironmentSettingsState>
    public val environments: StateFlow<List<EnvironmentDescriptor>>

    public fun details(environmentId: EnvironmentId): Unit
    public fun edit(token: String): Unit
    public fun updateDisplayName(token: String, displayName: String): Unit
    public fun save(token: String): Unit
    public fun requestDelete(token: String): Unit
    public fun confirmDelete(token: String): Unit
    public fun connect(): Unit
    public fun updateConnectDisplayName(token: String, displayName: String): Unit
    public fun setConnectForeground(token: String, foreground: Boolean): Unit
    public fun generateConnectCommand(token: String): Unit
    public fun refreshShells(token: String): Unit
    public fun setDefaultShell(token: String, shellName: String?): Unit
    public fun addShell(token: String): Unit
    public fun editShell(token: String, shellName: String): Unit
    public fun updateShellDraft(token: String, transform: (EnvironmentShellDraft) -> EnvironmentShellDraft): Unit
    public fun saveShell(token: String): Unit
    public fun requestDeleteShell(token: String, shellName: String): Unit
    public fun confirmDeleteShell(token: String): Unit
    public fun dismiss(token: String): Unit
    public fun hidePage()
    override fun close(): Unit
}
