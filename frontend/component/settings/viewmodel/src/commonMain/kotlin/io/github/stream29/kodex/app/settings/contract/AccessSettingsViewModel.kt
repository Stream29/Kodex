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
import kotlin.time.Duration.Companion.milliseconds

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
    onAccountEmailStatus: (UserContext, AccountEmailStatus?) -> Unit,
): AccessSettingsViewModel =
    AccessSettingsPageOwner(dataSource, ownerScope, backendUrl, onAccountEmailStatus)

private class AccessSettingsPageOwner(
    private val source: AccessSettingsDataSource,
    private val ownerScope: CoroutineScope,
    override val backendUrl: String?,
    private val onAccountEmailStatus: (UserContext, AccountEmailStatus?) -> Unit,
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
        launchPageOperation(
            kind = PageOperationKind.MetadataRefresh,
            prepare = { state -> if (state.observedEnvironments != null) Unit else null },
            clear = { it.copy(error = null) },
        ) { scope, mountKey, caller, _ ->
            try {
                refreshMetadata(scope, mountKey, caller, environmentMount = true, tokensOnly = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!closed && pageScope === scope && isActive) {
                    val diagnostic = failure.settingsDiagnostic("Could not load device tokens.")
                    snapshot.update { state ->
                        if (state.mountKey === mountKey && state.caller == caller) state.copy(error = diagnostic) else state
                    }
                }
            }
        }
    }

    override fun refresh() {
        val current = snapshot.value
        if (current.busy || current.refreshing || reveal.value != null) {
            snapshot.update { it.copy(refreshPending = true) }
            return
        }
        launchPageOperation(
            kind = PageOperationKind.MetadataRefresh,
            prepare = { state -> state.observedEnvironments != null },
            clear = { it.copy(error = null, tokenError = null, emailError = null) },
            claimEmailWithMetadata = { environmentMount -> !environmentMount },
        ) { scope, mountKey, caller, environmentMount ->
            try {
                refreshMetadata(scope, mountKey, caller, environmentMount, tokensOnly = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!closed && pageScope === scope && isActive) {
                    val diagnostic = failure.settingsDiagnostic("Could not load access metadata.")
                    snapshot.update { state ->
                        if (state.mountKey === mountKey && state.caller == caller) state.copy(error = diagnostic) else state
                    }
                }
            }
        }
    }

    override fun refreshEmail() = launchPageOperation(
        kind = PageOperationKind.EmailRefresh,
        prepare = { Unit },
        clear = { it.copy(emailError = null) },
    ) { scope, mountKey, caller, _ ->
        readAndPublishEmail(scope, mountKey, caller)
    }

    override fun sendAccountEmailCode(
        email: String,
        currentPassword: String,
        onResult: (AccountEmailCodeOutcome) -> Unit,
    ) = launchPageOperation(
        kind = PageOperationKind.EmailWrite,
        prepare = prepare@{ current ->
            val normalizedEmail = validateEmailWrite(current, email, currentPassword) {
                onResult(AccountEmailCodeOutcome.Failed(it))
            } ?: return@prepare null
            val cooldownUntil = current.emailCooldownUntil
            val now = Clock.System.now()
            if (cooldownUntil != null && cooldownUntil > now) {
                val remaining = ((cooldownUntil - now).inWholeMilliseconds + 999L) / 1000L
                onResult(AccountEmailCodeOutcome.Failed("Wait ${remaining.coerceAtLeast(1L)}s before requesting another code."))
                return@prepare null
            }
            AccountEmailCodeRequest(normalizedEmail, currentPassword)
        },
        clear = { it.copy(emailNotice = null) },
    ) { scope, mountKey, caller, request ->
        val result = runEmailCall(
            scope = scope,
            mountKey = mountKey,
            caller = caller,
            op = EmailOp.Send,
            knownSecrets = emailKnownSecrets(email, request.email, request.password, null),
            onFailure = { onResult(AccountEmailCodeOutcome.Failed(it)) },
        ) {
            source.sendAccountEmailCode(request)
        } ?: return@launchPageOperation
        val delivery = result.delivery
        if (delivery == null) {
            if (isActiveEmailOperation(scope, mountKey, caller)) {
                onResult(
                    AccountEmailCodeOutcome.Failed(
                        "Could not send a verification code. Check the email address and current password.",
                    ),
                )
            }
            return@launchPageOperation
        }
        val issued = AccountEmailCodeOutcome.Issued(
            delivery = delivery,
            cooldownSeconds = checkNotNull(result.cooldownSeconds) {
                "Issued email code result must include cooldownSeconds."
            },
            expiresAt = checkNotNull(result.expiresAt) {
                "Issued email code result must include expiresAt."
            },
        )
        val cooldownRemainingMillis = checkNotNull(result.cooldownRemainingMillis) {
            "Issued email code result must include cooldownRemainingMillis."
        }
        if (cooldownRemainingMillis > 0 && isActiveEmailOperation(scope, mountKey, caller)) {
            val nextCooldownUntil = Clock.System.now() + cooldownRemainingMillis.milliseconds
            snapshot.update { state ->
                if (state.mountKey !== mountKey || state.caller != caller) state
                else {
                    val existing = state.emailCooldownUntil
                    state.copy(
                        emailCooldownUntil = if (existing == null || nextCooldownUntil > existing) nextCooldownUntil else existing,
                    )
                }
            }
        }
        if (isActiveEmailOperation(scope, mountKey, caller)) {
            onResult(issued)
        }
    }

    override fun confirmAccountEmail(
        email: String,
        currentPassword: String,
        code: String,
        onResult: (AccountEmailConfirmOutcome) -> Unit,
    ) = launchPageOperation(
        kind = PageOperationKind.EmailWrite,
        prepare = prepare@{ current ->
            val normalizedEmail = validateEmailWrite(current, email, currentPassword) {
                onResult(AccountEmailConfirmOutcome.Failed(it))
            } ?: return@prepare null
            val normalizedCode = code.trim(' ')
            if (normalizedCode.length != 8 || !normalizedCode.all { it in '0'..'9' }) {
                onResult(AccountEmailConfirmOutcome.Failed("Enter the 8-digit verification code."))
                return@prepare null
            }
            ConfirmEmailRequest(normalizedEmail, currentPassword, normalizedCode)
        },
        clear = { it.copy(emailNotice = null) },
    ) { scope, mountKey, caller, request ->
        val result = runEmailCall(
            scope = scope,
            mountKey = mountKey,
            caller = caller,
            op = EmailOp.Confirm,
            knownSecrets = emailKnownSecrets(email, request.email, request.password, request.code),
            onFailure = { onResult(AccountEmailConfirmOutcome.Failed(it)) },
        ) {
            source.confirmAccountEmail(request)
        } ?: return@launchPageOperation
        when (result) {
            EmailConfirmation.Verified -> {
                if (!isActiveEmailOperation(scope, mountKey, caller)) return@launchPageOperation
                var invalidated = false
                snapshot.update { current ->
                    if (current.mountKey === mountKey && current.caller == caller) {
                        invalidated = true
                        current.copy(
                            emailStatus = null,
                            emailError = null,
                            emailNotice = "Email verification succeeded.",
                        )
                    } else {
                        invalidated = false
                        current
                    }
                }
                if (!invalidated) return@launchPageOperation
                onAccountEmailStatus(caller, null)
                if (!isActiveEmailOperation(scope, mountKey, caller)) return@launchPageOperation
                val refreshFailure = try {
                    metadataFailureEmail("Could not refresh email verification status.") {
                        refreshEmailStatus(scope, mountKey, caller)
                    }
                } catch (cancelled: CancellationException) {
                    if (isActiveEmailOperation(scope, mountKey, caller)) {
                        onResult(AccountEmailConfirmOutcome.VerifiedNeedsRefresh)
                    }
                    throw cancelled
                }
                if (!isActiveEmailOperation(scope, mountKey, caller)) return@launchPageOperation
                if (refreshFailure == null) {
                    onResult(AccountEmailConfirmOutcome.Verified)
                } else {
                    snapshot.update { current ->
                        if (current.mountKey === mountKey && current.caller == caller) {
                            current.copy(emailError = refreshFailure)
                        } else current
                    }
                    if (isActiveEmailOperation(scope, mountKey, caller)) {
                        onResult(AccountEmailConfirmOutcome.VerifiedNeedsRefresh)
                    }
                }
            }
            EmailConfirmation.Rejected -> {
                if (isActiveEmailOperation(scope, mountKey, caller)) {
                    onResult(
                        AccountEmailConfirmOutcome.Failed(
                            "Could not verify the email address. Check the email address, current password, and code.",
                        ),
                    )
                }
            }
        }
    }

    private suspend fun handleEmailCallFailure(
        scope: CoroutineScope,
        mountKey: Any,
        caller: UserContext,
        failure: Exception,
        op: EmailOp,
        knownSecrets: List<String>,
    ): String {
        val call = failure.findBusinessCall()
        val reported = (call?.failure as? BusinessCallFailure.Reported)?.error
        val summary = call?.emailOperationDiagnostic(knownSecrets)
        val message = when {
            reported?.code == BusinessErrorCode.EMAIL_VERIFICATION_DISABLED -> {
                val refreshFailure = metadataFailureEmail("Could not refresh email verification status.") {
                    refreshEmailStatus(scope, mountKey, caller)
                }
                if (isActiveEmailOperation(scope, mountKey, caller) && refreshFailure != null) {
                    snapshot.update {
                        if (it.mountKey === mountKey && it.caller == caller) it.copy(emailError = refreshFailure) else it
                    }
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
                    refreshEmailStatus(scope, mountKey, caller)
                }
                if (isActiveEmailOperation(scope, mountKey, caller) && refreshFailure != null) {
                    snapshot.update {
                        if (it.mountKey === mountKey && it.caller == caller) it.copy(emailError = refreshFailure) else it
                    }
                }
                "Could not confirm the email verification result. Check the refreshed email status before retrying."
            }
            else ->
                "Could not confirm whether a verification code was issued. If a code arrives, you can still enter it, or wait before retrying."
        }
        return if (summary == null) message else "$message\n$summary"
    }

    private suspend fun refreshMetadata(
        scope: CoroutineScope,
        mountKey: Any,
        caller: UserContext,
        environmentMount: Boolean,
        tokensOnly: Boolean,
    ) {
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
                    state.copy(refreshPending = false)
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
                        val email = if (!environmentMount) {
                            async(start = CoroutineStart.UNDISPATCHED) {
                                try {
                                    readAndPublishEmail(scope, mountKey, caller)
                                } finally {
                                    releaseEmailRefreshing(scope, mountKey, caller)
                                }
                            }
                        } else {
                            null
                        }
                        val tokens = async(start = CoroutineStart.UNDISPATCHED) {
                            metadataFailure("Could not load device tokens.") {
                                tokensPublished = refreshTokens(scope, mountKey, caller)
                            }
                        }
                        val passkeys = async(start = CoroutineStart.UNDISPATCHED) {
                            metadataFailure("Could not load passkeys.", ::refreshPasskeys)
                        }
                        val envEmail = if (environmentMount) {
                            async(start = CoroutineStart.UNDISPATCHED) {
                                metadataFailureEmail("Could not load email verification status.") {
                                    refreshEmailStatus(scope, mountKey, caller)
                                }
                            }
                        } else {
                            null
                        }
                        val t = tokens.await()
                        val p = passkeys.await()
                        val e = envEmail?.await()
                        email?.await()
                        if (e != null && isActiveEmailOperation(scope, mountKey, caller)) {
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
                if (consumedPending && !tokensPublished && !closed && pageScope === scope && scope.isActive) {
                    snapshot.update { state ->
                        if (state.mountKey !== mountKey || state.caller != caller || state.refreshPending) state
                        else state.copy(refreshPending = true)
                    }
                }
            }
            val current = snapshot.value
            val shouldFollowUp = environmentMount &&
                !closed &&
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
                if (failures.isNotEmpty() && !closed && pageScope === scope && currentCoroutineContext().isActive) {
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

    private suspend fun refreshEmailStatus(scope: CoroutineScope, mountKey: Any, caller: UserContext) {
        currentCoroutineContext().ensureActive()
        val status = source.accountEmail()
        currentCoroutineContext().ensureActive()
        if (!isActiveEmailOperation(scope, mountKey, caller)) return
        var published = false
        snapshot.update { current ->
            if (current.mountKey === mountKey && current.caller == caller) {
                published = true
                current.copy(emailStatus = status, emailError = null)
            } else {
                published = false
                current
            }
        }
        if (published && isActiveEmailOperation(scope, mountKey, caller)) onAccountEmailStatus(caller, status)
    }

    private suspend fun readAndPublishEmail(scope: CoroutineScope, mountKey: Any, caller: UserContext) {
        val failure = metadataFailureEmail("Could not load email verification status.") {
            refreshEmailStatus(scope, mountKey, caller)
        }
        if (isActiveEmailOperation(scope, mountKey, caller) && failure != null) {
            snapshot.update {
                if (it.mountKey === mountKey && it.caller == caller) it.copy(emailError = failure) else it
            }
        }
    }

    private fun releaseEmailRefreshing(scope: CoroutineScope, mountKey: Any, caller: UserContext) {
        if (!closed && pageScope === scope) {
            snapshot.update { current ->
                if (current.mountKey === mountKey && current.caller == caller) {
                    current.copy(emailRefreshing = false)
                } else current
            }
        }
    }

    private suspend fun isActiveEmailOperation(scope: CoroutineScope, mountKey: Any, caller: UserContext): Boolean =
        !closed &&
            currentCoroutineContext().isActive &&
            pageScope === scope &&
            scope.isActive &&
            snapshot.value.let { it.mountKey === mountKey && it.caller == caller }

    private fun validateEmailWrite(
        current: AccessSettingsState,
        email: String,
        currentPassword: String,
        onFailed: (String) -> Unit,
    ): String? {
        if (current.emailStatus?.enabled != true) {
            onFailed("Email verification is currently disabled.")
            return null
        }
        val parsedEmail = parseLoginIdentity(email) as? LoginIdentity.Email
        if (parsedEmail == null) {
            onFailed("Enter a valid email address.")
            return null
        }
        if (currentPassword.isEmpty()) {
            onFailed("Enter your current password.")
            return null
        }
        return parsedEmail.value
    }

    private suspend fun <R : Any> runEmailCall(
        scope: CoroutineScope,
        mountKey: Any,
        caller: UserContext,
        op: EmailOp,
        knownSecrets: List<String>,
        onFailure: (String) -> Unit,
        call: suspend () -> R,
    ): R? {
        val failure = try {
            val result = call()
            currentCoroutineContext().ensureActive()
            return result.takeIf { isActiveEmailOperation(scope, mountKey, caller) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            error
        }
        currentCoroutineContext().ensureActive()
        if (!isActiveEmailOperation(scope, mountKey, caller)) return null
        val message = handleEmailCallFailure(scope, mountKey, caller, failure, op, knownSecrets)
        if (isActiveEmailOperation(scope, mountKey, caller)) onFailure(message)
        return null
    }

    private suspend fun metadataFailureEmail(message: String, read: suspend () -> Unit): String? = try {
        read()
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        val summary = failure.findBusinessCall()?.emailOperationDiagnostic(listOfNotNull(snapshot.value.emailStatus?.email))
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
    ) = launchPageOperation(
        kind = if (refreshing) PageOperationKind.MetadataRefresh else PageOperationKind.Write,
        prepare = { Unit },
        clear = { it.copy(error = null, tokenError = if (clearTokenError) null else it.tokenError) },
    ) { scope, _, _, _ ->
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
        }
    }

    private fun <T : Any> launchPageOperation(
        kind: PageOperationKind = PageOperationKind.Write,
        prepare: (AccessSettingsState) -> T?,
        clear: (AccessSettingsState) -> AccessSettingsState,
        claimEmailWithMetadata: (T) -> Boolean = { false },
        block: suspend CoroutineScope.(scope: CoroutineScope, mountKey: Any, caller: UserContext, prepared: T) -> Unit,
    ) {
        val scope = pageScope ?: return
        val state = snapshot.value
        val caller = state.caller ?: return
        val blocked = when (kind) {
            PageOperationKind.EmailWrite, PageOperationKind.EmailRefresh -> state.emailBlocked
            PageOperationKind.Write, PageOperationKind.MetadataRefresh -> state.busy || state.refreshing
        }
        if (closed || !scope.isActive || blocked || reveal.value != null) return
        val prepared = prepare(state) ?: return
        val mountKey = state.mountKey
        val claimEmail = kind == PageOperationKind.MetadataRefresh && claimEmailWithMetadata(prepared)
        snapshot.update { current ->
            val cleared = clear(current)
            when (kind) {
                PageOperationKind.Write, PageOperationKind.EmailWrite -> cleared.copy(busy = true)
                PageOperationKind.EmailRefresh -> cleared.copy(emailRefreshing = true)
                PageOperationKind.MetadataRefresh -> cleared.copy(
                    metadataRefreshing = true,
                    emailRefreshing = if (claimEmail) true else current.emailRefreshing,
                )
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                block(scope, mountKey, caller, prepared)
            } finally {
                if (!closed && pageScope === scope) {
                    snapshot.update { current ->
                        if (current.mountKey !== mountKey || current.caller != caller) current
                        else when (kind) {
                            PageOperationKind.Write, PageOperationKind.EmailWrite -> current.copy(busy = false)
                            PageOperationKind.EmailRefresh -> current.copy(emailRefreshing = false)
                            PageOperationKind.MetadataRefresh -> current.copy(metadataRefreshing = false)
                        }
                    }
                }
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

private enum class PageOperationKind {
    Write,
    EmailWrite,
    EmailRefresh,
    MetadataRefresh,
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
private fun BusinessCallException.emailOperationDiagnostic(knownSecrets: List<String>): String? {
    val parts = mutableListOf<String>()
    routeId?.takeIf { SafeDiagnosticToken.matches(it) && knownSecrets.none { s -> s == it } }?.let {
        parts += "Route: $it"
    }
    if (failure !is BusinessCallFailure.Reported) {
        when (failure) {
            BusinessCallFailure.NotSent -> parts += "Not sent"
            BusinessCallFailure.Unconfirmed -> parts += "Outcome unconfirmed"
            BusinessCallFailure.Transient -> parts += "Connection interrupted"
            is BusinessCallFailure.Reported -> Unit
        }
    }
    val reported = reportedError
    if (reported != null) {
        parts += "HTTP ${reported.code.status} ${reported.code.name}"
        reported.effect?.let { parts += "Effect: ${it.name}" }
        reported.requestId.takeIf { SafeDiagnosticToken.matches(it) && knownSecrets.none { s -> s == it } }?.let {
            parts += "Request ID: $it"
        }
    } else {
        detail?.lineSequence()?.firstOrNull()?.let { first ->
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
