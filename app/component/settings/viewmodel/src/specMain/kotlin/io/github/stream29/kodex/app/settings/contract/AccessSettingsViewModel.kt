package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.rpc.models.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** Operator operations. A create response is the only operation that returns a plaintext token. */
public interface AccessSettingsDataSource {
    public suspend fun listDeviceTokens(): List<AccessDeviceToken>
    public suspend fun createDeviceToken(request: CreateAccessDeviceToken): IssuedAccessDeviceToken
    public suspend fun revokeDeviceToken(id: String): Boolean
    public suspend fun listPasskeys(): List<AccessPasskey>
    public suspend fun deletePasskey(id: String): Boolean
    public suspend fun changePassword(request: ChangeAccessPassword): AccessPasswordChangeResult
    public suspend fun logoutAllBrowserSessions(): Unit
}

/** Redacted metadata and credential-safe operation diagnostics. Null lists have not loaded. */
public data class AccessSettingsState(
    public val tokens: List<AccessDeviceToken>? = null,
    public val passkeys: List<AccessPasskey>? = null,
    public val busy: Boolean = false,
    public val refreshing: Boolean = false,
    public val error: String? = null,
)

/** In-memory content of the one-time modal. Never persist, log, or publish as an application effect. */
public class AccessTokenReveal(public val token: String, public val command: String)

/** The browser bridge's display-safe failure, never a raw WebAuthn payload. */
public class AccessPasskeyRegistrationException(message: String) : IllegalStateException(message)

/** Local to one Settings owner; commands and lifecycle calls run on its interaction dispatcher. */
public interface AccessSettingsViewModel : AutoCloseable {
    /** Public HTTP(S) backend endpoint, not the local host's proxy origin. */
    public val backendUrl: String?
    public val state: StateFlow<AccessSettingsState>
    public val tokenReveal: StateFlow<AccessTokenReveal?>

    /** Activate the page and read its metadata. A repeated show does nothing. */
    public fun showPage(): Unit
    /** Clear the modal, drop pending plaintext delivery, and release page operations. */
    public fun hidePage(): Unit
    /** Clear any issued secret and suppress delivery from an outstanding create. */
    public fun dismissTokenReveal(): Unit
    public fun refresh(): Unit
    public fun createToken(request: CreateAccessDeviceToken, onCreated: () -> Unit = {}): Unit
    public fun revokeToken(id: String): Unit
    public fun deletePasskey(id: String): Unit

    /**
     * Invoke the supplied direct-auth browser adapter, then refresh passkeys. Only a renderer
     * that exposes the native registration bridge should call this. The adapter starts on
     * the caller's stack to preserve user activation.
     */
    public fun registerPasskey(
        label: String,
        register: suspend (String) -> Unit,
        onRegistered: () -> Unit = {},
    ): Unit
    /** Report success (null) or the dialog's error while the originating page is still active. */
    public fun changePassword(currentPassword: String, newPassword: String, onResult: (String?) -> Unit): Unit
    public fun logoutAllBrowsers(): Unit
    override fun close(): Unit
}

/**
 * Creates an inactive page. Only one operation is admitted at a time while active. Failures
 * preserve diagnostics without exposing credential payloads. Cancellation does not imply rollback.
 */
public expect fun createAccessSettingsViewModel(
    dataSource: AccessSettingsDataSource,
    ownerScope: CoroutineScope,
    backendUrl: String?,
): AccessSettingsViewModel
