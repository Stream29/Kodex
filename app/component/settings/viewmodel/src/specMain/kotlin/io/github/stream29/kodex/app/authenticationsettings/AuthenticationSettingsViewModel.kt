package io.github.stream29.kodex.app.authenticationsettings

import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationOperationState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.flow.StateFlow
import kotlin.coroutines.cancellation.CancellationException

/**
 * Host-owned read sources and capabilities for cloud OpenAI multi-credential management.
 * Closing the child only releases its observations/waiters; it never closes these sources.
 */
public interface AuthenticationSettingsDependencies {
    /** Currently active credential id (BackendSettings.activeCredentialId), or null. */
    public val activeCredentialId: StateFlow<String?>

    /** Public summaries of Postgres-managed credentials. Never contains tokens. */
    public val credentials: StateFlow<List<CloudOpenAiCredentialSummary>>

    /** Active credential authentication state summary containing no tokens. */
    public val authentication: StateFlow<SettingsAuthenticationState>

    /** Application-owned failure flag; survives Settings closing. */
    public val operationFailure: StateFlow<Boolean>

    /**
     * Switch [BackendSettings.activeCredentialId] via CAS write queue.
     *
     * @throws CancellationException if admission is cancelled.
     */
    public fun selectCredential(credentialId: String?): Boolean

    /**
     * Rename an existing credential while enforcing unique labels.
     *
     * @throws CancellationException if cancelled.
     */
    public suspend fun renameCredential(id: String, label: String): CloudOpenAiCredentialSummary

    /**
     * Delete credential [credentialId] only. Missing credentials succeed; does not change settings.
     *
     * @throws CancellationException if cancelled.
     */
    public suspend fun remove(credentialId: String): Unit

    /**
     * Request opening the Login modal for [target] (CreateNew or Relogin).
     *
     * @throws CancellationException if intent delivery is cancelled.
     */
    public fun openLogin(target: OpenAiOAuthTarget): Unit

    /** Record a non-cancellation failure at the shared authority without logging credentials. */
    public fun reportFailure(failure: Throwable): Unit

    /** Acknowledge the shared failure. */
    public fun dismissFailure(): Unit
}

/** Identity of one visible delete confirmation targeting a specific credential. */
public class AuthenticationLogoutConfirmation(
    public val credentialId: String,
    public val label: String,
)

/** Complete renderer projection for OpenAI authentication and multi-credential management. */
public data class AuthenticationSettingsState(
    public val activeCredentialId: String?,
    public val credentials: List<CloudOpenAiCredentialSummary> = emptyList(),
    public val authentication: SettingsAuthenticationState,
    public val operation: SettingsAuthenticationOperationState = SettingsAuthenticationOperationState.Idle,
    public val confirmation: AuthenticationLogoutConfirmation? = null,
    public val operationFailure: Boolean = false,
    public val closed: Boolean = false,
)

/** Settings authentication interaction, confined to the owner's interaction dispatcher. */
public interface AuthenticationSettingsViewModel : AutoCloseable {
    public val state: StateFlow<AuthenticationSettingsState>

    /** Switch active credential via BackendSettings CAS. */
    public fun selectCredential(credentialId: String?): Boolean

    /** Open login dialog for adding a new credential with an optional initial [label]. */
    public fun requestAddCredential(label: String? = null): Unit

    /** Open login dialog for re-logging in to an existing [credentialId]. */
    public fun requestRelogin(credentialId: String): Unit

    /** Rename an existing credential [id] to [label]. */
    public fun renameCredential(id: String, label: String): Unit

    /** Open delete confirmation for [credentialId] unless busy/closed. */
    public fun requestLogout(credentialId: String, label: String): Unit

    /** Confirm deletion once iff [expected] is the exact visible confirmation. */
    public fun confirmLogout(expected: AuthenticationLogoutConfirmation): Unit

    /** Cancel only the exact visible confirmation. */
    public fun cancelLogout(expected: AuthenticationLogoutConfirmation): Unit

    /** Discard unconfirmed modal intent on navigation away. */
    public fun hidePage(): Unit

    /** Clear local Failed and acknowledge shared failure. */
    public fun dismissFailure(): Unit

    override fun close(): Unit
}
