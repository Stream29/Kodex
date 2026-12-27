package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.env.protocol.daemonRegistrationCommand
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.formatBusinessCallFailureMessage
import io.github.stream29.kodex.mcp.contract.redactMcpDiagnostic
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.identity.UserContext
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
    private var revealVersion: Any? = null

    override fun showPage(caller: UserContext) {
        if (closed || pageScope != null) return
        snapshot.value = AccessSettingsState(caller = caller)
        pageScope = CoroutineScope(ownerScope.coroutineContext + Job(ownerScope.coroutineContext[Job]))
        refresh()
    }

    override fun hidePage() {
        revealVersion = null
        reveal.value = null
        val previous = pageScope
        pageScope = null
        previous?.cancel()
        snapshot.value = AccessSettingsState()
    }

    override fun dismissTokenReveal(requestKey: Any) {
        if (revealVersion !== requestKey) return
        revealVersion = null
        reveal.value = null
    }

    override fun refresh() {
        val current = snapshot.value
        if (current.busy || current.refreshing || reveal.value != null) {
            snapshot.update { it.copy(refreshPending = true) }
            return
        }
        runOperation("Could not load access metadata.", refreshing = true) { refreshMetadata() }
    }

    private suspend fun refreshMetadata() {
        snapshot.update { it.copy(refreshPending = false) }
        val (tokenFailure, passkeyFailure) = coroutineScope {
            val tokens = async(start = CoroutineStart.UNDISPATCHED) {
                metadataFailure("Could not load device tokens.", ::refreshTokens)
            }
            val passkeys = async(start = CoroutineStart.UNDISPATCHED) {
                metadataFailure("Could not load passkeys.", ::refreshPasskeys)
            }
            tokens.await() to passkeys.await()
        }
        val failures = listOfNotNull(tokenFailure, passkeyFailure)
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    private fun tokenFailure(key: Any, message: String) {
        snapshot.update { it.copy(tokenError = AccessTokenError(key, message)) }
    }

    override fun createToken(request: CreateAccessDeviceToken, requestKey: Any, isCurrent: () -> Boolean) {
        if (!isCurrent()) return
        runOperation(
            "Could not confirm token creation. Refresh and check the token list before retrying.",
            credentialPayload = true,
            onFailure = { if (revealVersion === requestKey && isCurrent()) tokenFailure(requestKey, it) },
        ) {
            revealVersion = requestKey
            val issued = source.createDeviceToken(request)
            currentCoroutineContext().ensureActive()
            check(issued.metadata.role == request.role && issued.metadata.environmentId == request.environmentId)
            snapshot.update { current ->
                current.copy(tokens = current.tokens?.filterNot { it.id == issued.metadata.id }?.plus(issued.metadata))
            }
            if (revealVersion === requestKey && isCurrent()) {
                reveal.value = AccessTokenReveal(requestKey, issued.token, accessTokenCommand(backendUrl, issued))
            }
        }
    }

    override fun revokeToken(id: String, presentationKey: Any) = runOperation(
        "Could not confirm token revocation. Refresh before retrying.",
        onFailure = { tokenFailure(presentationKey, it) },
    ) {
        val revoked = source.revokeDeviceToken(id)
        metadataFailure("Could not refresh device tokens.", ::refreshTokens)?.let(::fail)
        if (!revoked) tokenFailure(presentationKey, "The token was not revoked. Check the current token list.")
    }

    override fun deletePasskey(id: String) = runOperation("Could not confirm passkey deletion. Refresh before retrying.") {
        val deleted = source.deletePasskey(id)
        currentCoroutineContext().ensureActive()
        if (deleted) {
            snapshot.update { current -> current.copy(passkeys = current.passkeys?.filterNot { it.id == id }) }
        } else {
            val refreshFailure = metadataFailure("Could not refresh passkeys.", ::refreshPasskeys)
            fail(listOfNotNull("The passkey was not deleted. Check the current passkey list.", refreshFailure).joinToString("\n"))
        }
    }

    override fun registerPasskey(
        label: String,
        register: suspend (String) -> Unit,
        onRegistered: () -> Unit,
    ) {
        if (label.isBlank()) return
        runOperation("Could not confirm passkey registration. Refresh before retrying.") {
            try {
                register(label.trim())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: AccessPasskeyRegistrationException) {
                currentCoroutineContext().ensureActive()
                fail("Could not confirm passkey registration. ${failure.message}")
                return@runOperation
            } catch (_: Exception) {
                // Unclassified WebAuthn failures can contain the authenticator response.
                currentCoroutineContext().ensureActive()
                fail("Could not confirm passkey registration. Refresh before retrying.")
                return@runOperation
            }
            currentCoroutineContext().ensureActive()
            onRegistered()
            metadataFailure("Passkey registered, but the passkey list could not be refreshed.", ::refreshPasskeys)
                ?.let(::fail)
        }
    }

    override fun changePassword(currentPassword: String, newPassword: String, onResult: (String?) -> Unit) =
        runOperation(
            "Could not confirm the password change. Browser sessions may have been signed out.",
            credentialPayload = true,
            knownSecrets = listOf(currentPassword, newPassword),
            onFailure = onResult,
        ) {
            val result = try {
                source.changePassword(ChangeAccessPassword(currentPassword, newPassword))
            } catch (failure: BusinessCallException) {
                val reported = (failure.failure as? BusinessCallFailure.Reported)?.error
                if (reported?.code == BusinessErrorCode.BUSY && reported.effect == BusinessEffect.NotApplied) {
                    currentCoroutineContext().ensureActive()
                    onResult("The authentication service is busy. Your password was not changed. Try again shortly.")
                    return@runOperation
                }
                throw failure
            }
            currentCoroutineContext().ensureActive()
            onResult(when (result) {
                AccessPasswordChangeResult.Changed -> null
                AccessPasswordChangeResult.WrongPassword -> "The current password is incorrect."
                AccessPasswordChangeResult.InvalidNewPassword -> "The new password does not meet the backend requirements."
                AccessPasswordChangeResult.RateLimited -> "Too many attempts. Wait before trying again."
                AccessPasswordChangeResult.Uninitialized -> "Set up the administrator account before changing its password."
            })
        }

    override fun logoutAllBrowsers() =
        runOperation("Could not confirm browser sign-out. Check your browser sessions before retrying.") {
            source.logoutAllBrowserSessions()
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

    private suspend fun metadataFailure(message: String, read: suspend () -> Unit): String? = try {
        read()
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        failure.settingsDiagnostic(message)
    }

    private fun runOperation(
        error: String,
        credentialPayload: Boolean = false,
        knownSecrets: List<String> = emptyList(),
        refreshing: Boolean = false,
        onFailure: (String) -> Unit = ::fail,
        block: suspend () -> Unit,
    ) {
        val scope = pageScope ?: return
        val state = snapshot.value
        if (!scope.isActive || state.busy || state.refreshing || reveal.value != null) return
        snapshot.update { it.copy(busy = !refreshing, refreshing = refreshing, error = null, tokenError = null) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (pageScope === scope && isActive) {
                    val diagnostic = if (credentialPayload) {
                        listOfNotNull(error, failure.credentialOperationDiagnostic(knownSecrets)).joinToString("\n")
                    } else failure.settingsDiagnostic(error)
                    onFailure(diagnostic)
                }
            } finally {
                if (pageScope === scope) snapshot.update { it.copy(busy = false, refreshing = false) }
            }
        }
    }

    private fun fail(message: String) {
        if (pageScope?.isActive == true) snapshot.update { it.copy(error = message) }
    }
}

/**
 * Token issuance and password change can put secrets in raw HTTP bodies or decode errors.
 * Keep the validated business error and response metadata, not a sampled body or parser cause.
 */
private fun Exception.credentialOperationDiagnostic(knownSecrets: List<String>): String? {
    val call = this as? BusinessCallException ?: return null
    val detail = call.detail?.lineSequence()?.firstOrNull()?.takeIf {
        // These transport summaries precede any sampled body or parser input.
        it.startsWith("Unexpected HTTP ") || it.startsWith("Could not decode JSON response (HTTP ")
    }
    val message = formatBusinessCallFailureMessage(call.failure, call.routeId, detail)
    val reported = call.reportedError
    val diagnostic = if (reported == null || reported == (call.failure as? BusinessCallFailure.Reported)?.error) {
        message
    } else {
        "$message; ${formatBusinessCallFailureMessage(BusinessCallFailure.Reported(reported))}"
    }
    return redactMcpDiagnostic(diagnostic, knownSecrets)
}

/** POSIX shell arguments; '=' keeps values starting with '-' from being parsed as other options. */
internal fun accessTokenCommand(backendUrl: String?, issued: IssuedAccessDeviceToken): String {
    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    if (issued.metadata.role == AccessDeviceRole.Agent) return daemonRegistrationCommand(backendUrl)
    return "kodex config login --backend-url=${quote(backendUrl ?: "<backend-url>")} --token=${quote(issued.token)}"
}
