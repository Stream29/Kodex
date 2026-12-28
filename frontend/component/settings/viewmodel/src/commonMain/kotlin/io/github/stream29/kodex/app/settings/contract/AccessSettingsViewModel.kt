package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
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
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

public actual fun managedEnvironmentProjection(
    environments: List<EnvironmentDescriptor>,
): Map<EnvironmentId, Boolean> = buildMap {
    for (environment in environments) {
        if (!environment.readOnly) {
            put(environment.environmentId, environment.status == EnvironmentStatus.Revoked)
        }
    }
}

public actual fun createAccessSettingsViewModel(
    dataSource: AccessSettingsDataSource,
    ownerScope: CoroutineScope,
    backendUrl: String?,
    onAccountEmailStatus: (UserContext, AccountEmailStatus) -> Unit,
): AccessSettingsViewModel =
    AccessSettingsPageOwner(dataSource, ownerScope, backendUrl, onAccountEmailStatus)

private class AccessSettingsPageOwner(
    private val source: AccessSettingsDataSource,
    private val ownerScope: CoroutineScope,
    override val backendUrl: String?,
    private val onAccountEmailStatus: (UserContext, AccountEmailStatus) -> Unit,
) : AccessSettingsViewModel {
    private val snapshot = MutableStateFlow(AccessSettingsState())
    private val reveal = MutableStateFlow<AccessTokenReveal?>(null)
    override val state = snapshot.asStateFlow()
    override val tokenReveal = reveal.asStateFlow()
    private var pageScope: CoroutineScope? = null
    private var closed = false
    private var revealVersion: Any? = null

    override fun showPage(caller: UserContext, observedEnvironments: Map<EnvironmentId, Boolean>?) {
        if (closed || pageScope != null) return
        snapshot.value = AccessSettingsState(
            caller = caller,
            observedEnvironments = observedEnvironments?.toMap(),
        )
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

    override fun onEnvironmentsChanged(
        mountKey: Any,
        observedEnvironments: Map<EnvironmentId, Boolean>,
        deferRefresh: Boolean,
    ) {
        val scope = pageScope ?: return
        if (closed || !scope.isActive) return
        val current = snapshot.value
        if (current.mountKey !== mountKey || current.observedEnvironments == null) return
        val nextProjection = observedEnvironments.toMap()
        var changed = false
        snapshot.update { state ->
            if (state.mountKey !== mountKey ||
                state.observedEnvironments == null ||
                state.observedEnvironments == nextProjection
            ) {
                changed = false
                state
            } else {
                changed = true
                state.copy(observedEnvironments = nextProjection, refreshPending = true)
            }
        }
        if (!changed) return
        val updated = snapshot.value
        if (deferRefresh || updated.busy || updated.refreshing || reveal.value != null) return
        runOperation("Could not load device tokens.", refreshing = true, clearTokenError = false) {
            refreshMetadata(tokensOnly = true)
        }
    }

    override fun refresh() {
        val current = snapshot.value
        if (current.busy || current.refreshing || reveal.value != null) {
            snapshot.update { it.copy(refreshPending = true) }
            return
        }
        runOperation("Could not load access metadata.", refreshing = true) {
            refreshMetadata(tokensOnly = false)
        }
    }

    override fun refreshEmail() {
        val current = snapshot.value
        if (current.busy || current.refreshing || reveal.value != null) return
        val scope = pageScope ?: return
        val caller = current.caller ?: return
        if (!scope.isActive) return
        snapshot.update { it.copy(refreshing = true, emailError = null) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val failure = metadataFailureEmail("Could not load email verification status.") {
                    refreshEmailStatus(scope, caller)
                }
                if (pageScope === scope && isActive && failure != null) {
                    snapshot.update { if (it.caller == caller) it.copy(emailError = failure) else it }
                }
            } finally {
                if (pageScope === scope) snapshot.update { it.copy(refreshing = false) }
            }
        }
    }

    override fun sendAccountEmailCode(
        email: String,
        currentPassword: String,
        onResult: (AccountEmailCodeOutcome) -> Unit,
    ) {
        val scope = pageScope ?: return
        val current = snapshot.value
        val caller = current.caller ?: return
        if (!scope.isActive || current.busy || current.refreshing || reveal.value != null) return
        if (current.emailStatus?.enabled != true) {
            onResult(AccountEmailCodeOutcome.Failed("Email verification is currently disabled."))
            return
        }
        val parsedEmail = parseLoginIdentity(email) as? LoginIdentity.Email
        if (parsedEmail == null) {
            onResult(AccountEmailCodeOutcome.Failed("Enter a valid email address."))
            return
        }
        if (currentPassword.isEmpty()) {
            onResult(AccountEmailCodeOutcome.Failed("Enter your current password."))
            return
        }
        val cooldownUntil = current.emailCooldownUntil
        val now = Clock.System.now()
        if (cooldownUntil != null && cooldownUntil > now) {
            val remaining = ((cooldownUntil - now).inWholeMilliseconds + 999L) / 1000L
            onResult(AccountEmailCodeOutcome.Failed("Wait ${remaining.coerceAtLeast(1L)}s before requesting another code."))
            return
        }
        val normalizedEmail = parsedEmail.value
        val knownSecrets = emailKnownSecrets(email, normalizedEmail, currentPassword, null)
        snapshot.update { it.copy(busy = true, error = null, tokenError = null, emailNotice = null) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = try {
                    source.sendAccountEmailCode(AccountEmailCodeRequest(normalizedEmail, currentPassword))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (pageScope !== scope || snapshot.value.caller != caller) return@launch
                    val message = handleEmailCallFailure(scope, caller, failure, EmailOp.Send, knownSecrets)
                    if (pageScope === scope && isActive && snapshot.value.caller == caller) {
                        onResult(AccountEmailCodeOutcome.Failed(message))
                    }
                    return@launch
                }
                currentCoroutineContext().ensureActive()
                if (pageScope !== scope || snapshot.value.caller != caller) return@launch
                val delivery = result.delivery
                if (delivery == null) {
                    onResult(
                        AccountEmailCodeOutcome.Failed(
                            "Could not send a verification code. Check the email address and current password.",
                        ),
                    )
                    return@launch
                }
                val cooldown = result.cooldownSeconds?.takeIf { it > 0 }
                if (cooldown != null) {
                    val nextCooldownUntil = Clock.System.now() + cooldown.seconds
                    snapshot.update { state ->
                        if (state.caller != caller) state
                        else {
                            val existing = state.emailCooldownUntil
                            state.copy(
                                emailCooldownUntil = if (existing == null || nextCooldownUntil > existing) nextCooldownUntil else existing,
                            )
                        }
                    }
                }
                onResult(AccountEmailCodeOutcome.Issued(delivery, cooldown, result.expiresAt))
            } finally {
                if (pageScope === scope) snapshot.update { it.copy(busy = false) }
            }
        }
    }

    override fun confirmAccountEmail(
        email: String,
        currentPassword: String,
        code: String,
        onResult: (AccountEmailConfirmOutcome) -> Unit,
    ) {
        val scope = pageScope ?: return
        val current = snapshot.value
        val caller = current.caller ?: return
        if (!scope.isActive || current.busy || current.refreshing || reveal.value != null) return
        if (current.emailStatus?.enabled != true) {
            onResult(AccountEmailConfirmOutcome.Failed("Email verification is currently disabled."))
            return
        }
        val parsedEmail = parseLoginIdentity(email) as? LoginIdentity.Email
        if (parsedEmail == null) {
            onResult(AccountEmailConfirmOutcome.Failed("Enter a valid email address."))
            return
        }
        if (currentPassword.isEmpty()) {
            onResult(AccountEmailConfirmOutcome.Failed("Enter your current password."))
            return
        }
        val normalizedCode = code.trim(' ')
        if (normalizedCode.length != 8 || !normalizedCode.all { it in '0'..'9' }) {
            onResult(AccountEmailConfirmOutcome.Failed("Enter the 8-digit verification code."))
            return
        }
        val normalizedEmail = parsedEmail.value
        val knownSecrets = emailKnownSecrets(email, normalizedEmail, currentPassword, normalizedCode)
        snapshot.update { it.copy(busy = true, error = null, tokenError = null, emailNotice = null) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = try {
                    source.confirmAccountEmail(ConfirmEmailRequest(normalizedEmail, currentPassword, normalizedCode))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (pageScope !== scope || snapshot.value.caller != caller) return@launch
                    val message = handleEmailCallFailure(scope, caller, failure, EmailOp.Confirm, knownSecrets)
                    if (pageScope === scope && isActive && snapshot.value.caller == caller) {
                        onResult(AccountEmailConfirmOutcome.Failed(message))
                    }
                    return@launch
                }
                currentCoroutineContext().ensureActive()
                if (pageScope !== scope || snapshot.value.caller != caller) return@launch
                when (result) {
                    EmailConfirmation.Verified -> {
                        val refreshFailure = metadataFailureEmail("Could not refresh email verification status.") {
                            refreshEmailStatus(scope, caller)
                        }
                        if (pageScope !== scope || !isActive || snapshot.value.caller != caller) return@launch
                        if (refreshFailure == null) {
                            snapshot.update { it.copy(emailNotice = "Email address verified.") }
                            onResult(AccountEmailConfirmOutcome.Verified)
                        } else {
                            snapshot.update { it.copy(emailError = refreshFailure) }
                            onResult(
                                AccountEmailConfirmOutcome.VerifiedRefreshFailed(
                                    listOf(
                                        "Email address verified, but could not refresh the current email status. Refresh before closing.",
                                        refreshFailure,
                                    ).joinToString("\n"),
                                ),
                            )
                        }
                    }
                    EmailConfirmation.Rejected -> {
                        onResult(
                            AccountEmailConfirmOutcome.Failed(
                                "Could not verify the email address. Check the email address, current password, and code.",
                            ),
                        )
                    }
                }
            } finally {
                if (pageScope === scope) snapshot.update { it.copy(busy = false) }
            }
        }
    }

    private suspend fun handleEmailCallFailure(
        scope: CoroutineScope,
        caller: UserContext,
        failure: Exception,
        op: EmailOp,
        knownSecrets: List<String>,
    ): String {
        val call = failure.findBusinessCall()
        val reported = (call?.failure as? BusinessCallFailure.Reported)?.error
        val summary = failure.emailOperationDiagnostic(knownSecrets)
        val message = when {
            reported?.code == BusinessErrorCode.EMAIL_VERIFICATION_DISABLED -> {
                val refreshFailure = metadataFailureEmail("Could not refresh email verification status.") {
                    refreshEmailStatus(scope, caller)
                }
                if (pageScope === scope && currentCoroutineContext().isActive && refreshFailure != null) {
                    snapshot.update { if (it.caller == caller) it.copy(emailError = refreshFailure) else it }
                }
                "Email verification is currently disabled."
            }
            reported?.code == BusinessErrorCode.RATE_LIMITED ->
                "Too many attempts. Wait before trying again."
            reported?.code == BusinessErrorCode.BUSY && reported.effect == BusinessEffect.NotApplied ->
                when (op) {
                    EmailOp.Send -> "The email verification service is busy. No code was issued. Try again shortly."
                    EmailOp.Confirm -> "The email verification service is busy. Your email was not changed. Try again shortly."
                }
            reported?.code == BusinessErrorCode.INVALID_REQUEST ->
                when (op) {
                    EmailOp.Send -> "Invalid request. Check the email address and try again."
                    EmailOp.Confirm -> "Invalid request. Check the email address and code and try again."
                }
            reported?.code == BusinessErrorCode.UNAUTHENTICATED ->
                "Your session has expired. Sign in again before retrying."
            reported?.code == BusinessErrorCode.FORBIDDEN ->
                "Email verification changes are not permitted from this session."
            reported?.code == BusinessErrorCode.UPGRADE_REQUIRED ->
                "A client update is required before changing your email address."
            call?.failure is BusinessCallFailure.NotSent ->
                when (op) {
                    EmailOp.Send -> "The request was not sent. Check your connection and try again."
                    EmailOp.Confirm -> "The request was not sent. Your email was not changed. Check your connection and try again."
                }
            reported != null && reported.effect == BusinessEffect.NotApplied && reported.code != BusinessErrorCode.INTERNAL ->
                when (op) {
                    EmailOp.Send -> "Could not issue a verification code."
                    EmailOp.Confirm -> "The email verification request was rejected."
                }
            op == EmailOp.Confirm -> {
                val refreshFailure = metadataFailureEmail("Could not refresh email verification status.") {
                    refreshEmailStatus(scope, caller)
                }
                if (pageScope === scope && currentCoroutineContext().isActive && refreshFailure != null) {
                    snapshot.update { if (it.caller == caller) it.copy(emailError = refreshFailure) else it }
                }
                "Could not confirm the email verification result. Check the refreshed email status before retrying."
            }
            else ->
                "Could not confirm whether a verification code was issued. If a code arrives, you can still enter it, or wait before retrying."
        }
        return if (summary == null) message else "$message\n$summary"
    }

    private suspend fun refreshMetadata(tokensOnly: Boolean) {
        val scope = pageScope ?: return
        val initial = snapshot.value
        val caller = initial.caller ?: return
        val mountKey = initial.mountKey
        val environmentMount = initial.observedEnvironments != null
        var pendingTokensOnly = tokensOnly
        var passkeyFailure: String? = null
        while (true) {
            var consumedPending = false
            snapshot.update { state ->
                if (state.mountKey !== mountKey || state.caller != caller) {
                    consumedPending = false
                    state
                } else {
                    consumedPending = state.refreshPending
                    state.copy(
                        refreshPending = false,
                        emailError = if (pendingTokensOnly) state.emailError else null,
                    )
                }
            }
            var tokensPublished = false
            var tokenFailure: String? = null
            try {
                if (pendingTokensOnly) {
                    tokenFailure = metadataFailure("Could not load device tokens.") {
                        tokensPublished = refreshTokens(scope, mountKey, caller)
                    }
                } else {
                    val (tFailure, pFailure) = coroutineScope {
                        val tokens = async(start = CoroutineStart.UNDISPATCHED) {
                            metadataFailure("Could not load device tokens.") {
                                tokensPublished = refreshTokens(scope, mountKey, caller)
                            }
                        }
                        val passkeys = async(start = CoroutineStart.UNDISPATCHED) {
                            metadataFailure("Could not load passkeys.", ::refreshPasskeys)
                        }
                        val email = async(start = CoroutineStart.UNDISPATCHED) {
                            metadataFailureEmail("Could not load email verification status.") {
                                refreshEmailStatus(scope, caller)
                            }
                        }
                        val t = tokens.await()
                        val p = passkeys.await()
                        val e = email.await()
                        if (pageScope === scope && currentCoroutineContext().isActive && e != null) {
                            snapshot.update {
                                if (it.mountKey === mountKey && it.caller == caller) it.copy(emailError = e) else it
                            }
                        }
                        t to p
                    }
                    tokenFailure = tFailure
                    passkeyFailure = pFailure
                }
            } finally {
                if (consumedPending && !tokensPublished && pageScope === scope && scope.isActive) {
                    snapshot.update { state ->
                        if (state.mountKey !== mountKey || state.caller != caller || state.refreshPending) state
                        else state.copy(refreshPending = true)
                    }
                }
            }
            val current = snapshot.value
            val shouldFollowUp = environmentMount &&
                pageScope === scope &&
                scope.isActive &&
                currentCoroutineContext().isActive &&
                current.mountKey === mountKey &&
                current.caller == caller &&
                current.observedEnvironments != null &&
                tokensPublished &&
                current.refreshPending
            if (!shouldFollowUp) {
                val failures = listOfNotNull(tokenFailure, passkeyFailure)
                if (failures.isNotEmpty() && pageScope === scope && currentCoroutineContext().isActive) {
                    snapshot.update { state ->
                        if (state.mountKey !== mountKey || state.caller != caller) state
                        else state.copy(error = failures.joinToString("\n"))
                    }
                }
                return
            }
            pendingTokensOnly = true
        }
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
        val scope = pageScope ?: return@runOperation
        val initial = snapshot.value
        val caller = initial.caller ?: return@runOperation
        val revoked = source.revokeDeviceToken(id)
        metadataFailure("Could not refresh device tokens.") {
            refreshTokens(scope, initial.mountKey, caller)
        }?.let(::fail)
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

    private suspend fun refreshTokens(scope: CoroutineScope, mountKey: Any, caller: UserContext): Boolean {
        currentCoroutineContext().ensureActive()
        val tokens = source.listDeviceTokens()
        currentCoroutineContext().ensureActive()
        if (pageScope !== scope || !scope.isActive) return false
        var published = false
        snapshot.update { current ->
            if (current.mountKey !== mountKey || current.caller != caller) {
                published = false
                current
            } else {
                published = true
                current.copy(tokens = tokens)
            }
        }
        return published
    }

    private suspend fun refreshPasskeys() {
        currentCoroutineContext().ensureActive()
        val passkeys = source.listPasskeys()
        currentCoroutineContext().ensureActive()
        snapshot.update { it.copy(passkeys = passkeys) }
    }

    private suspend fun refreshEmailStatus(scope: CoroutineScope, caller: UserContext) {
        currentCoroutineContext().ensureActive()
        val status = source.accountEmail()
        currentCoroutineContext().ensureActive()
        if (pageScope !== scope || snapshot.value.caller != caller) return
        snapshot.update { it.copy(emailStatus = status, emailError = null) }
        onAccountEmailStatus(caller, status)
    }

    private suspend fun metadataFailureEmail(message: String, read: suspend () -> Unit): String? = try {
        read()
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        val summary = failure.emailOperationDiagnostic(listOfNotNull(snapshot.value.emailStatus?.email))
        if (summary == null) message else "$message\n$summary"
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
        clearTokenError: Boolean = true,
        onFailure: (String) -> Unit = ::fail,
        block: suspend () -> Unit,
    ) {
        val scope = pageScope ?: return
        val state = snapshot.value
        if (!scope.isActive || state.busy || state.refreshing || reveal.value != null) return
        snapshot.update {
            it.copy(
                busy = !refreshing,
                refreshing = refreshing,
                error = null,
                tokenError = if (clearTokenError) null else it.tokenError,
            )
        }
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

private enum class EmailOp { Send, Confirm }

private val SafeDiagnosticToken = Regex("[A-Za-z0-9._:-]{1,128}")
private val SafeHttpStatusSummary = Regex("""(?:Unexpected HTTP |Could not decode JSON response \(HTTP )(\d{3})\b""")
private val EmailLikePattern = Regex("""[^\s"'<>(),;:\\/]+@[^\s"'<>(),;:\\/]+""")

private fun emailKnownSecrets(
    rawEmail: String,
    normalizedEmail: String,
    password: String,
    code: String?,
): List<String> = listOfNotNull(
    rawEmail.takeIf(String::isNotEmpty),
    normalizedEmail.takeIf(String::isNotEmpty),
    password.takeIf(String::isNotEmpty),
    code?.takeIf(String::isNotEmpty),
)

private fun Throwable.findBusinessCall(): BusinessCallException? {
    val seen = mutableListOf<Throwable>()
    fun find(error: Throwable): BusinessCallException? {
        if (seen.any { it === error }) return null
        if (error is BusinessCallException) return error
        seen += error
        return error.cause?.let(::find) ?: error.suppressedExceptions.firstNotNullOfOrNull(::find)
    }
    return find(this)
}

/**
 * Email endpoints carry addresses, passwords, and one-time codes. Emit only validated
 * protocol metadata; never include raw messages, bodies, details, parser causes, or inputs.
 */
private fun Exception.emailOperationDiagnostic(knownSecrets: List<String>): String? {
    val call = findBusinessCall() ?: return null
    val parts = mutableListOf<String>()
    call.routeId?.takeIf { SafeDiagnosticToken.matches(it) && knownSecrets.none { s -> s == it } }?.let {
        parts += "Route: $it"
    }
    if (call.failure !is BusinessCallFailure.Reported) {
        when (call.failure) {
            BusinessCallFailure.NotSent -> parts += "Not sent"
            BusinessCallFailure.Unconfirmed -> parts += "Outcome unconfirmed"
            BusinessCallFailure.Transient -> parts += "Connection interrupted"
            is BusinessCallFailure.Reported -> Unit
        }
    }
    val reported = call.reportedError
    if (reported != null) {
        parts += "HTTP ${reported.code.status} ${reported.code.name}"
        reported.effect?.let { parts += "Effect: ${it.name}" }
        reported.requestId.takeIf { SafeDiagnosticToken.matches(it) && knownSecrets.none { s -> s == it } }?.let {
            parts += "Request ID: $it"
        }
    } else {
        call.detail?.lineSequence()?.firstOrNull()?.let { first ->
            SafeHttpStatusSummary.find(first)?.groupValues?.getOrNull(1)
        }?.let { status ->
            parts += "HTTP $status"
        }
    }
    if (parts.isEmpty()) return null
    return EmailLikePattern.replace(parts.joinToString("; "), "<redacted>")
}

/** POSIX shell arguments; '=' keeps values starting with '-' from being parsed as other options. */
internal fun accessTokenCommand(backendUrl: String?, issued: IssuedAccessDeviceToken): String {
    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    if (issued.metadata.role == AccessDeviceRole.Agent) return daemonRegistrationCommand(backendUrl)
    return "kodex config login --backend-url=${quote(backendUrl ?: "<backend-url>")} --token=${quote(issued.token)}"
}
