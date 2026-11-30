package io.github.stream29.kodex.app.environmentsettings

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import kotlinx.coroutines.flow.StateFlow

/**
 * Host-owned read source and revocation capability for registered execution environments.
 * Closing the child releases only its local waiters/observations, never the shared Backend.
 */
public interface EnvironmentSettingsDependencies {
    /** Live environment inventory led by built-in `"local"`. */
    public val environments: StateFlow<List<EnvironmentDescriptor>>
    /** Shared application failure flag; survives Settings closing. */
    public val operationFailure: StateFlow<Boolean>

    /**
     * Revoke registered daemon environment [environmentId]. Built-in `"local"` returns `false`.
     */
    public suspend fun revoke(environmentId: EnvironmentId): Boolean

    /** Record an ordinary non-cancellation failure at the shared failure authority. */
    public fun reportFailure(failure: Throwable): Unit

    /** Acknowledge the shared failure flag upon a successful command. */
    public fun dismissFailure(): Unit
}

/**
 * Settings management ViewModel for execution environments (`SettingsPage.Environments`).
 *
 * Built-in `"local"` and already-`Revoked` environments cannot be revoked; calling
 * [revokeEnvironment] on them is a safe no-op. In-flight revocations are tracked in
 * [revokingEnvironmentIds] so duplicate clicks on the same environment are ignored.
 * Ordinary RPC errors report to the shared `operationFailure` authority; cancellation propagates.
 */
public interface EnvironmentSettingsViewModel : AutoCloseable {
    public val environments: StateFlow<List<EnvironmentDescriptor>>
    public val revokingEnvironmentIds: StateFlow<Set<EnvironmentId>>
    public fun revokeEnvironment(environmentId: EnvironmentId): Unit
    override fun close(): Unit
}
