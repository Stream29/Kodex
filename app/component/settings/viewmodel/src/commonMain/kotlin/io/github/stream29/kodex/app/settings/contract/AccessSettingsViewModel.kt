package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.rpc.models.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

public actual fun createAccessSettingsViewModel(
    dataSource: AccessSettingsDataSource,
    ownerScope: CoroutineScope,
    backendUrl: String?,
): AccessSettingsViewModel =
    AccessSettingsPageOwner(dataSource, ownerScope, backendUrl)

private class AccessSettingsPageOwner(
    private val source: AccessSettingsDataSource,
    private val ownerScope: CoroutineScope,
    override val backendUrl: String?,
) : AccessSettingsViewModel {
    private val snapshot = MutableStateFlow(AccessSettingsState())
    private val reveal = MutableStateFlow<AccessTokenReveal?>(null)
    override val state = snapshot.asStateFlow()
    override val tokenReveal = reveal.asStateFlow()
    private var pageScope: CoroutineScope? = null
    private var closed = false
    private var revealVersion = 0L

    override fun showPage() {
        if (closed || pageScope != null) return
        pageScope = CoroutineScope(ownerScope.coroutineContext + Job(ownerScope.coroutineContext[Job]))
        refresh()
    }

    override fun hidePage() {
        dismissTokenReveal()
        val previous = pageScope
        pageScope = null
        previous?.cancel()
        snapshot.value = AccessSettingsState()
    }

    override fun dismissTokenReveal() {
        revealVersion++
        reveal.value = null
    }

    override fun refresh() = runOperation("Could not load access metadata.") {
        var failed = false
        try {
            refreshTokens()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
        try {
            refreshPasskeys()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
        if (failed) fail("Could not load all access metadata. Refresh to try again.")
    }

    override fun createToken(request: CreateAccessDeviceToken) =
        runOperation("Could not confirm token creation. Refresh and check the token list before retrying.") {
            val version = revealVersion
            val issued = source.createDeviceToken(request)
            currentCoroutineContext().ensureActive()
            snapshot.update { current ->
                current.copy(tokens = current.tokens?.filterNot { it.id == issued.metadata.id }?.plus(issued.metadata))
            }
            if (version == revealVersion) {
                reveal.value = AccessTokenReveal(issued.token, accessTokenCommand(backendUrl, issued))
            }
        }

    override fun revokeToken(id: String) = runOperation("Could not confirm token revocation. Refresh before retrying.") {
        val revoked = source.revokeDeviceToken(id)
        refreshTokens()
        if (!revoked) fail("The token was not revoked. Check the current token list.")
    }

    override fun deletePasskey(id: String) = runOperation("Could not confirm passkey deletion. Refresh before retrying.") {
        val deleted = source.deletePasskey(id)
        refreshPasskeys()
        if (!deleted) fail("The passkey was not deleted. Check the current passkey list.")
    }

    override fun registerPasskey(label: String, register: suspend (String) -> Unit) {
        if (label.isBlank()) return
        runOperation("Could not confirm passkey registration. Refresh before retrying.") {
            register(label.trim())
            refreshPasskeys()
        }
    }

    override fun changePassword(currentPassword: String, newPassword: String) =
        runOperation("Could not confirm the password change. Browser sessions may have been signed out.") {
            val result = source.changePassword(ChangeAccessPassword(currentPassword, newPassword))
            currentCoroutineContext().ensureActive()
            when (result) {
                AccessPasswordChangeResult.Changed -> notice("Password changed. All browser sessions were signed out.")
                AccessPasswordChangeResult.WrongPassword -> fail("The current password is incorrect.")
                AccessPasswordChangeResult.InvalidNewPassword -> fail("The new password does not meet the backend requirements.")
                AccessPasswordChangeResult.RateLimited -> fail("Too many attempts. Wait before trying again.")
                AccessPasswordChangeResult.Uninitialized -> fail("Set up the administrator account before changing its password.")
            }
        }

    override fun logoutAllBrowsers() =
        runOperation("Could not confirm browser sign-out. Check your browser sessions before retrying.") {
            source.logoutAllBrowserSessions()
            currentCoroutineContext().ensureActive()
            notice("All browser sessions were signed out.")
        }

    override fun close() {
        closed = true
        hidePage()
    }

    private suspend fun refreshTokens() {
        currentCoroutineContext().ensureActive()
        val tokens = source.listDeviceTokens()
        currentCoroutineContext().ensureActive()
        snapshot.update { it.copy(tokens = tokens) }
    }

    private suspend fun refreshPasskeys() {
        currentCoroutineContext().ensureActive()
        val passkeys = source.listPasskeys()
        currentCoroutineContext().ensureActive()
        snapshot.update { it.copy(passkeys = passkeys) }
    }

    private fun runOperation(error: String, block: suspend () -> Unit) {
        val scope = pageScope ?: return
        if (!scope.isActive || snapshot.value.busy || reveal.value != null) return
        snapshot.update { it.copy(busy = true, error = null, notice = null) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // RPC or browser errors can embed credential material. Never forward/log them.
                if (pageScope === scope && isActive) fail(error)
            } finally {
                if (pageScope === scope) snapshot.update { it.copy(busy = false) }
            }
        }
    }

    private fun fail(message: String) = snapshot.update { it.copy(error = message) }
    private fun notice(message: String) = snapshot.update { it.copy(notice = message) }
}

/** POSIX shell arguments; '=' keeps values starting with '-' from being parsed as other options. */
internal fun accessTokenCommand(backendUrl: String?, issued: IssuedAccessDeviceToken): String {
    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    val agent = issued.metadata.role == AccessDeviceRole.Agent
    return buildString {
        append(if (agent) "kodex daemon register" else "kodex config login")
        append(" --backend-url=").append(quote(backendUrl ?: "<backend-url>"))
        append(" --token=").append(quote(issued.token))
        if (agent) {
            append(" --env-id=").append(quote(issued.metadata.environmentId ?: "<environment-id>"))
            if (backendUrl?.startsWith("http://") == true) append(" --allow-insecure-local")
        }
    }
}
