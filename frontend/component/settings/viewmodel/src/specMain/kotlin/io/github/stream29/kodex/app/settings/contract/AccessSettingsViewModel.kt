package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.identity.UserContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

/** Maps each non-read-only environment to whether it is revoked. */
public expect fun managedEnvironmentProjection(
    environments: List<EnvironmentDescriptor>,
): Map<EnvironmentId, Boolean>

/** Operator operations. A create response is the only operation that returns a plaintext token. */
public interface AccessSettingsDataSource {
    public suspend fun listDeviceTokens(): List<AccessDeviceToken>
    public suspend fun createDeviceToken(request: CreateAccessDeviceToken): IssuedAccessDeviceToken
    public suspend fun revokeDeviceToken(id: String): Boolean
    public suspend fun listPasskeys(): List<AccessPasskey>
    public suspend fun deletePasskey(id: String): Boolean
    public suspend fun changePassword(request: ChangeAccessPassword): AccessPasswordChangeResult
    public suspend fun logoutAllBrowserSessions(): Unit
    public suspend fun accountEmail(): AccountEmailStatus
    public suspend fun sendAccountEmailCode(request: AccountEmailCodeRequest): EmailCodeResult
    public suspend fun confirmAccountEmail(request: ConfirmEmailRequest): EmailConfirmation
}

/** Result of requesting an account email verification code. */
public sealed interface AccountEmailCodeOutcome {
    /**
     * Receipt for a single issuance (does not prove delivery, current validity, or resend eligibility).
     * Public construction and `copy` require [cooldownSeconds] to be positive (`> 0`).
     */
    public data class Issued(
        public val delivery: EmailDelivery,
        public val cooldownSeconds: Int,
        public val expiresAt: Instant,
    ) : AccountEmailCodeOutcome {
        init {
            require(cooldownSeconds > 0) {
                "Issued account email code results must include positive cooldownSeconds."
            }
        }
    }

    public data class Failed(public val message: String) : AccountEmailCodeOutcome
}

/** Result of confirming an account email address with a verification code. */
public sealed interface AccountEmailConfirmOutcome {
    public data object Verified : AccountEmailConfirmOutcome
    public data object VerifiedNeedsRefresh : AccountEmailConfirmOutcome
    public data class Failed(public val message: String) : AccountEmailConfirmOutcome
}

/** Redacted metadata and credential-safe operation diagnostics. Null lists have not loaded. */
public data class AccessSettingsState(
    public val caller: UserContext? = null,
    /** Stable across metadata updates, distinct on every activation even for the same caller. */
    public val mountKey: Any = Any(),
    /** Baseline projection of manageable environments for the active Environments mount; null on Profile or inactive. */
    public val observedEnvironments: Map<EnvironmentId, Boolean>? = null,
    public val refreshPending: Boolean = false,
    public val tokens: List<AccessDeviceToken>? = null,
    public val passkeys: List<AccessPasskey>? = null,
    public val emailStatus: AccountEmailStatus? = null,
    public val emailCooldownUntil: Instant? = null,
    public val emailError: String? = null,
    public val emailNotice: String? = null,
    public val busy: Boolean = false,
    public val metadataRefreshing: Boolean = false,
    public val emailRefreshing: Boolean = false,
    public val error: String? = null,
    public val tokenError: AccessTokenError? = null,
) {
    /** True while either the metadata refresh round or the email status read is active. */
    public val refreshing: Boolean get() = metadataRefreshing || emailRefreshing

    /** True while email reads or writes are blocked by an active operation or non-Profile metadata refresh. */
    public val emailBlocked: Boolean get() = busy || emailRefreshing || (observedEnvironments != null && metadataRefreshing)

    override fun toString(): String {
        val emailSummary = emailStatus?.let {
            "configured=${it.email != null},verified=${it.verifiedAt != null},enabled=${it.enabled}"
        } ?: "null"
        return "AccessSettingsState(hasCaller=${caller != null}, observedEnvironments=${observedEnvironments?.size}, " +
            "refreshPending=$refreshPending, " +
            "tokens=${tokens?.size}, passkeys=${passkeys?.size}, email=$emailSummary, " +
            "hasEmailCooldown=${emailCooldownUntil != null}, hasEmailError=${emailError != null}, " +
            "hasEmailNotice=${emailNotice != null}, busy=$busy, metadataRefreshing=$metadataRefreshing, " +
            "emailRefreshing=$emailRefreshing, refreshing=$refreshing, emailBlocked=$emailBlocked, " +
            "hasError=${error != null}, hasTokenError=${tokenError != null})"
    }
}

/** Creation belongs to its dialog; revocation belongs to the presentation that opened the confirmation. */
public class AccessTokenError(private val key: Any, private val message: String) {
    public fun messageFor(owner: Any): String? = message.takeIf { key === owner }
}

/** In-memory content of the one-time modal. Never persist, log, or publish as an application effect. */
public class AccessTokenReveal(public val requestKey: Any, public val token: String, public val command: String)

/** The browser bridge's display-safe failure, never a raw WebAuthn payload. */
public class AccessPasskeyRegistrationException(message: String) : IllegalStateException(message)

/** Local to one Settings owner; commands and lifecycle calls run on its interaction dispatcher. */
public interface AccessSettingsViewModel : AutoCloseable {
    /** Public HTTP(S) backend endpoint, not the local host's proxy origin. */
    public val backendUrl: String?
    public val state: StateFlow<AccessSettingsState>
    public val tokenReveal: StateFlow<AccessTokenReveal?>

    /** Activate the page and read its metadata. A repeated show does nothing. */
    public fun showPage(caller: UserContext, observedEnvironments: Map<EnvironmentId, Boolean>?): Unit
    /** Clear the modal, drop pending plaintext delivery, and release page operations. */
    public fun hidePage(): Unit
    /** Only the initiating dialog may discard its pending or delivered result. */
    public fun dismissTokenReveal(requestKey: Any): Unit
    /** Record a changed manageable-environment projection and refresh device tokens when idle. */
    public fun onEnvironmentsChanged(
        mountKey: Any,
        observedEnvironments: Map<EnvironmentId, Boolean>,
        deferRefresh: Boolean,
    ): Unit
    public fun refresh(): Unit
    public fun refreshEmail(): Unit
    public fun sendAccountEmailCode(
        email: String,
        currentPassword: String,
        onResult: (AccountEmailCodeOutcome) -> Unit,
    ): Unit
    public fun confirmAccountEmail(
        email: String,
        currentPassword: String,
        code: String,
        onResult: (AccountEmailConfirmOutcome) -> Unit,
    ): Unit
    public fun createToken(request: CreateAccessDeviceToken, requestKey: Any, isCurrent: () -> Boolean): Unit
    public fun revokeToken(id: String, presentationKey: Any): Unit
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
 * Creates an inactive page. Only one write is admitted at a time while active, and same-slot reads
 * do not overlap; on Profile, email reads and writes may overlap with the tail of an active metadata
 * list refresh once the email sub-read has settled. Failures preserve diagnostics without exposing
 * credential payloads. Cancellation does not imply rollback.
 *
 * An outer null status in [onAccountEmailStatus] only notifies that the prior observation is invalidated.
 */
public expect fun createAccessSettingsViewModel(
    dataSource: AccessSettingsDataSource,
    ownerScope: CoroutineScope,
    backendUrl: String?,
    onAccountEmailStatus: (UserContext, AccountEmailStatus?) -> Unit = { _, _ -> },
): AccessSettingsViewModel
