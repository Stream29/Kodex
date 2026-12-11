package io.github.stream29.kodex.app.authenticationsettings

import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationOperation
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationOperationState
import io.github.stream29.kodex.mcp.contract.formatMcpDiagnostic
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

public actual fun createAuthenticationSettingsViewModel(
    dependencies: AuthenticationSettingsDependencies,
    ownerScope: CoroutineScope,
): AuthenticationSettingsViewModel = DefaultAuthenticationSettingsViewModel(dependencies, ownerScope)

private class DefaultAuthenticationSettingsViewModel(
    private val dependencies: AuthenticationSettingsDependencies,
    ownerScope: CoroutineScope,
) : AuthenticationSettingsViewModel {
    private val owner = Job(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private val mutable = MutableStateFlow(
        AuthenticationSettingsState(
            activeCredentialId = dependencies.activeCredentialId.value,
            credentials = dependencies.credentials.value,
            authentication = dependencies.authentication.value,
            operationFailure = dependencies.operationFailure.value,
        ),
    )
    override val state: StateFlow<AuthenticationSettingsState> = mutable.asStateFlow()
    private val active: Boolean get() = owner.isActive && !mutable.value.closed

    private val isBusy: Boolean
        get() = mutable.value.operation == SettingsAuthenticationOperationState.SigningOut ||
            mutable.value.operation == SettingsAuthenticationOperationState.Renaming

    init {
        scope.launch {
            dependencies.activeCredentialId.collect { mutable.value = mutable.value.copy(activeCredentialId = it) }
        }
        scope.launch {
            dependencies.credentials.collect { mutable.value = mutable.value.copy(credentials = it) }
        }
        scope.launch {
            dependencies.authentication.collect { mutable.value = mutable.value.copy(authentication = it) }
        }
        scope.launch {
            dependencies.operationFailure.collect { mutable.value = mutable.value.copy(operationFailure = it) }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    override fun selectCredential(credentialId: String?): Boolean {
        if (!active) return false
        return try {
            dependencies.selectCredential(credentialId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            dependencies.reportFailure(failure)
            false
        }
    }

    override fun requestAddCredential(label: String?) {
        if (!active) return
        val normalized = label?.trim()?.takeIf(String::isNotEmpty)
        deliverOpenLogin(OpenAiOAuthTarget.CreateNew(normalized))
    }

    override fun requestRelogin(credentialId: String) {
        if (!active || credentialId.isBlank()) return
        deliverOpenLogin(OpenAiOAuthTarget.Relogin(credentialId))
    }

    private fun deliverOpenLogin(target: OpenAiOAuthTarget) {
        try {
            dependencies.openLogin(target)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            dependencies.reportFailure(failure)
        }
    }

    override fun renameCredential(id: String, label: String) {
        if (!active || isBusy) return
        val trimmed = label.trim()
        if (id.isBlank() || trimmed.isEmpty()) return
        mutable.value = mutable.value.copy(
            confirmation = null,
            operation = SettingsAuthenticationOperationState.Renaming,
        )
        scope.launch {
            try {
                dependencies.renameCredential(id, trimmed)
                if (active) mutable.value = mutable.value.copy(operation = SettingsAuthenticationOperationState.Idle)
            } catch (cancelled: CancellationException) {
                if (active) mutable.value = mutable.value.copy(operation = SettingsAuthenticationOperationState.Idle)
                throw cancelled
            } catch (failure: Throwable) {
                if (active) {
                    mutable.value = mutable.value.copy(
                        operation = SettingsAuthenticationOperationState.Failed(
                            SettingsAuthenticationOperation.Rename, formatMcpDiagnostic(failure),
                        ),
                    )
                }
                dependencies.reportFailure(failure)
            }
        }
    }

    override fun requestLogout(credentialId: String, label: String) {
        if (!active || isBusy || credentialId.isBlank()) return
        mutable.value = mutable.value.copy(
            confirmation = AuthenticationLogoutConfirmation(credentialId, label),
        )
    }

    override fun confirmLogout(expected: AuthenticationLogoutConfirmation) {
        if (!active || mutable.value.confirmation !== expected || isBusy) return
        mutable.value = mutable.value.copy(
            confirmation = null,
            operation = SettingsAuthenticationOperationState.SigningOut,
        )
        scope.launch {
            try {
                dependencies.remove(expected.credentialId)
                if (active) mutable.value = mutable.value.copy(operation = SettingsAuthenticationOperationState.Idle)
            } catch (cancelled: CancellationException) {
                if (active) mutable.value = mutable.value.copy(operation = SettingsAuthenticationOperationState.Idle)
                throw cancelled
            } catch (failure: Throwable) {
                if (active) {
                    mutable.value = mutable.value.copy(
                        operation = SettingsAuthenticationOperationState.Failed(
                            SettingsAuthenticationOperation.Logout, formatMcpDiagnostic(failure),
                        ),
                    )
                }
                dependencies.reportFailure(failure)
            }
        }
    }

    override fun cancelLogout(expected: AuthenticationLogoutConfirmation) {
        if (active && mutable.value.confirmation === expected) {
            mutable.value = mutable.value.copy(confirmation = null)
        }
    }

    override fun hidePage() {
        if (active) mutable.value = mutable.value.copy(confirmation = null)
    }

    override fun dismissFailure() {
        if (!active) return
        if (mutable.value.operation is SettingsAuthenticationOperationState.Failed) {
            mutable.value = mutable.value.copy(operation = SettingsAuthenticationOperationState.Idle)
        }
        dependencies.dismissFailure()
    }

    override fun close() {
        if (mutable.value.closed) return
        mutable.value = mutable.value.copy(confirmation = null, closed = true)
        owner.cancel()
    }
}
