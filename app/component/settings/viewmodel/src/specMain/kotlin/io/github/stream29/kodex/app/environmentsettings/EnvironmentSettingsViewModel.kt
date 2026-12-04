package io.github.stream29.kodex.app.environmentsettings

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import kotlinx.coroutines.flow.StateFlow

/**
 * Host-owned read source, rename, and revocation capability for registered execution environments.
 * Closing the child releases only its local waiters/observations, never the shared Backend.
 */
public interface EnvironmentSettingsDependencies {
    /** Live inventory of registered daemon environments. */
    public val environments: StateFlow<List<EnvironmentDescriptor>>

    /** Shared application failure flag; survives Settings closing. */
    public val operationFailure: StateFlow<Boolean>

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

    /** Record an ordinary non-cancellation failure at the shared failure authority. */
    public fun reportFailure(failure: Throwable): Unit

    /** Acknowledge the shared failure flag upon a successful command. */
    public fun dismissFailure(): Unit
}

public sealed interface EnvironmentSettingsDialog {
    public data object Hidden : EnvironmentSettingsDialog

    public data class Details(
        public val token: String,
        public val environment: EnvironmentDescriptor,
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
    public val revokingEnvironmentIds: StateFlow<Set<EnvironmentId>>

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
    public fun dismiss(token: String): Unit
    public fun revokeEnvironment(environmentId: EnvironmentId): Unit
    override fun close(): Unit
}
