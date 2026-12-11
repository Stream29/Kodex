@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.authenticationsettings

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialStatus
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationOperation
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationOperationState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Instant

val authenticationSettingsViewModelTest by testSuite {
    test("initial observation and independent source summary changes execute no commands") {
        runTest {
            val deps = AuthenticationPorts()
            val vm = createAuthenticationSettingsViewModel(deps, backgroundScope)
            assertEquals(deps.activeCredentialId.value, vm.state.value.activeCredentialId)
            assertEquals(deps.credentials.value, vm.state.value.credentials)
            assertEquals(deps.authentication.value, vm.state.value.authentication)
            runCurrent()
            for (reason in OpenAiAuthState.Unavailable.entries) {
                deps.authentication.value = SettingsAuthenticationState.Unavailable(reason)
                runCurrent()
                assertEquals(deps.authentication.value, vm.state.value.authentication)
            }
            deps.activeCredentialId.value = "cred-2"
            runCurrent()
            assertEquals("cred-2", vm.state.value.activeCredentialId)
            assertTrue(deps.removed.isEmpty())
            assertTrue(deps.selectedWrites.isEmpty())
            assertTrue(deps.loginTargets.isEmpty())
            vm.close()
        }
    }

    test("credential switch admission is not publication and rejected writes are not failures") {
        runTest {
            val deps = AuthenticationPorts()
            val vm = createAuthenticationSettingsViewModel(deps, backgroundScope)
            assertTrue(vm.selectCredential("cred-2"))
            assertEquals("cred-1", vm.state.value.activeCredentialId)
            deps.admit = false
            assertFalse(vm.selectCredential(null))
            assertEquals(listOf<String?>("cred-2", null), deps.selectedWrites)
            assertTrue(deps.failures.isEmpty())
            vm.close()
            assertFalse(vm.selectCredential("cred-2"))
            assertEquals(2, deps.selectedWrites.size)
        }
    }

    test("confirmation captures target credential at command start not coroutine execution") {
        runTest {
            val deps = AuthenticationPorts()
            val vm = createAuthenticationSettingsViewModel(deps, backgroundScope)
            vm.requestLogout("cred-1", "Primary")
            val expected = assertNotNull(vm.state.value.confirmation)
            assertEquals("cred-1", expected.credentialId)
            assertEquals("Primary", expected.label)
            deps.activeCredentialId.value = "cred-2"
            vm.confirmLogout(expected)
            assertNull(vm.state.value.confirmation)
            assertEquals(SettingsAuthenticationOperationState.SigningOut, vm.state.value.operation)
            vm.confirmLogout(expected)
            vm.requestLogout("cred-2", "Secondary")
            runCurrent()
            assertEquals(listOf("cred-1"), deps.removed)
            assertEquals(SettingsAuthenticationOperationState.Idle, vm.state.value.operation)
            assertEquals(deps.authentication.value, vm.state.value.authentication)
            vm.close()
        }
    }

    test("confirmation identity stays pinned and stale callbacks cannot act") {
        runTest {
            val deps = AuthenticationPorts()
            val vm = createAuthenticationSettingsViewModel(deps, backgroundScope)
            runCurrent()
            vm.requestLogout("cred-1", "Primary")
            val old = assertNotNull(vm.state.value.confirmation)
            deps.activeCredentialId.value = "cred-2"
            runCurrent()
            assertSame(old, vm.state.value.confirmation)
            assertEquals("cred-2", vm.state.value.activeCredentialId)
            vm.requestLogout("cred-2", "Secondary")
            val next = assertNotNull(vm.state.value.confirmation)
            assertNotSame(old, next)
            vm.cancelLogout(old)
            vm.confirmLogout(old)
            assertSame(next, vm.state.value.confirmation)
            vm.cancelLogout(AuthenticationLogoutConfirmation("cred-2", "Secondary"))
            assertSame(next, vm.state.value.confirmation)
            vm.hidePage()
            vm.confirmLogout(next)
            runCurrent()
            assertTrue(deps.removed.isEmpty())
            vm.close()
        }
    }

    test("SigningOut suppresses duplicate remove/rename but not programmatic selection or unbound login") {
        runTest {
            val deps = AuthenticationPorts()
            val gate = CompletableDeferred<Unit>()
            deps.removeBody = { gate.await() }
            val vm = createAuthenticationSettingsViewModel(deps, backgroundScope)
            vm.requestLogout("cred-1", "Primary")
            vm.confirmLogout(assertNotNull(vm.state.value.confirmation))
            runCurrent()
            vm.requestLogout("cred-2", "Secondary")
            assertNull(vm.state.value.confirmation)
            vm.renameCredential("cred-2", "Blocked")
            assertTrue(deps.renames.isEmpty())
            assertTrue(vm.selectCredential("cred-2"))
            vm.requestAddCredential("Work")
            vm.requestRelogin("cred-2")
            vm.hidePage()
            vm.dismissFailure()
            assertEquals(SettingsAuthenticationOperationState.SigningOut, vm.state.value.operation)
            assertEquals(
                listOf(OpenAiOAuthTarget.CreateNew("Work"), OpenAiOAuthTarget.Relogin("cred-2")),
                deps.loginTargets,
            )
            assertEquals(listOf<String?>("cred-2"), deps.selectedWrites)
            assertEquals(listOf("cred-1"), deps.removed)
            gate.complete(Unit)
            runCurrent()
            assertEquals(SettingsAuthenticationOperationState.Idle, vm.state.value.operation)
            vm.close()
        }
    }

    test("rename enters Renaming state and handles conflict failures safely") {
        runTest {
            val deps = AuthenticationPorts()
            val vm = createAuthenticationSettingsViewModel(deps, backgroundScope)
            val gate = CompletableDeferred<Unit>()
            deps.renameBody = { _, _ -> gate.await() }
            vm.renameCredential("cred-1", "Renamed")
            runCurrent()
            assertEquals(SettingsAuthenticationOperationState.Renaming, vm.state.value.operation)
            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf("cred-1" to "Renamed"), deps.renames)
            assertEquals(SettingsAuthenticationOperationState.Idle, vm.state.value.operation)

            val failure = IllegalStateException("duplicate label")
            deps.renameBody = { _, _ -> throw failure }
            vm.renameCredential("cred-1", "Taken")
            runCurrent()
            assertEquals(
                SettingsAuthenticationOperationState.Failed(
                    SettingsAuthenticationOperation.Rename, "IllegalStateException: duplicate label",
                ),
                vm.state.value.operation,
            )
            assertEquals<List<Throwable>>(listOf(failure), deps.failures)
            assertTrue(vm.state.value.operationFailure)
            vm.dismissFailure()
            runCurrent()
            assertEquals(SettingsAuthenticationOperationState.Idle, vm.state.value.operation)
            vm.close()
        }
    }

    test("noncancel removal failure has local safe state plus shared reporting without rewriting summary") {
        runTest {
            val deps = AuthenticationPorts()
            val failure = IllegalStateException("private diagnostic")
            deps.removeBody = { throw failure }
            val vm = createAuthenticationSettingsViewModel(deps, backgroundScope)
            vm.requestLogout("cred-1", "Primary")
            vm.confirmLogout(assertNotNull(vm.state.value.confirmation))
            runCurrent()
            assertEquals(
                SettingsAuthenticationOperationState.Failed(
                    SettingsAuthenticationOperation.Logout, "IllegalStateException: private diagnostic",
                ),
                vm.state.value.operation,
            )
            assertEquals<List<Throwable>>(listOf(failure), deps.failures)
            assertTrue(vm.state.value.operationFailure)
            assertEquals(deps.authentication.value, vm.state.value.authentication)
            vm.dismissFailure()
            runCurrent()
            assertEquals(SettingsAuthenticationOperationState.Idle, vm.state.value.operation)
            assertFalse(vm.state.value.operationFailure)
            assertEquals(1, deps.dismissals)
            assertEquals(1, deps.removed.size)
            vm.close()
        }
    }

    test("remove cancellation is not shared failure and may leave shared summary unchanged") {
        runTest {
            val deps = AuthenticationPorts()
            deps.removeBody = { throw CancellationException("cancel") }
            val vm = createAuthenticationSettingsViewModel(deps, backgroundScope)
            vm.requestLogout("cred-1", "Primary")
            vm.confirmLogout(assertNotNull(vm.state.value.confirmation))
            runCurrent()
            assertEquals(SettingsAuthenticationOperationState.Idle, vm.state.value.operation)
            assertTrue(deps.failures.isEmpty())
            vm.close()
        }
    }

    test("synchronous port exceptions report once while cancellation propagates") {
        runTest {
            val deps = AuthenticationPorts()
            val vm = createAuthenticationSettingsViewModel(deps, backgroundScope)
            deps.writeError = IllegalStateException("write")
            deps.loginError = IllegalStateException("login")
            assertFalse(vm.selectCredential("cred-2"))
            vm.requestAddCredential()
            assertEquals(2, deps.failures.size)
            deps.writeError = CancellationException("cancel")
            deps.loginError = CancellationException("cancel")
            assertFailsWith<CancellationException> { vm.selectCredential("cred-2") }
            assertFailsWith<CancellationException> { vm.requestAddCredential() }
            assertEquals(2, deps.failures.size)
            vm.close()
        }
    }

    test("close cancels child wait and observation without closing shared sources or parent") {
        runTest {
            val deps = AuthenticationPorts()
            val waiting = CompletableDeferred<Unit>()
            var cancelled = false
            deps.removeBody = {
                try { waiting.await() } finally { cancelled = true }
            }
            val parent = Job()
            val vm = createAuthenticationSettingsViewModel(deps, CoroutineScope(coroutineContext + parent))
            vm.requestLogout("cred-1", "Primary")
            val token = assertNotNull(vm.state.value.confirmation)
            vm.confirmLogout(token)
            runCurrent()
            vm.close()
            vm.close()
            runCurrent()
            assertTrue(cancelled)
            assertTrue(parent.isActive)
            val closed = vm.state.value
            assertTrue(closed.closed)
            deps.activeCredentialId.value = "cred-2"
            deps.authentication.value = SettingsAuthenticationState.Unavailable(OpenAiAuthState.Unavailable.NotLoaded)
            deps.operationFailure.value = true
            vm.requestLogout("cred-2", "Secondary")
            vm.requestAddCredential()
            vm.requestRelogin("cred-2")
            vm.renameCredential("cred-2", "X")
            vm.confirmLogout(token)
            vm.cancelLogout(token)
            vm.hidePage()
            vm.dismissFailure()
            runCurrent()
            assertEquals(closed, vm.state.value)
            assertTrue(deps.loginTargets.isEmpty())
            assertTrue(deps.failures.isEmpty())
            parent.cancel()
        }
    }

    test("owner cancellation and already cancelled owner close the projection") {
        runTest {
            val parent = Job()
            val vm = createAuthenticationSettingsViewModel(AuthenticationPorts(), CoroutineScope(coroutineContext + parent))
            parent.cancel()
            runCurrent()
            assertTrue(vm.state.value.closed)
            val next = createAuthenticationSettingsViewModel(AuthenticationPorts(), CoroutineScope(coroutineContext + parent))
            assertTrue(next.state.value.closed)
        }
    }
}

private class AuthenticationPorts : AuthenticationSettingsDependencies {
    private val now = Instant.fromEpochSeconds(1_700_000_000)
    override val activeCredentialId = MutableStateFlow<String?>("cred-1")
    override val credentials = MutableStateFlow(
        listOf(
            CloudOpenAiCredentialSummary(
                id = "cred-1",
                label = "Primary",
                authMode = "chatgpt",
                email = "safe@example.test",
                status = CloudOpenAiCredentialStatus.Active,
                lastRefreshAt = now,
                updatedAt = now,
            ),
            CloudOpenAiCredentialSummary(
                id = "cred-2",
                label = "Secondary",
                authMode = "chatgpt",
                email = "second@example.test",
                status = CloudOpenAiCredentialStatus.Active,
                lastRefreshAt = now,
                updatedAt = now,
            ),
        ),
    )
    override val authentication = MutableStateFlow<SettingsAuthenticationState>(
        SettingsAuthenticationState.Authenticated(email = "safe@example.test"),
    )
    override val operationFailure = MutableStateFlow(false)
    val selectedWrites = mutableListOf<String?>()
    val renames = mutableListOf<Pair<String, String>>()
    val removed = mutableListOf<String>()
    val loginTargets = mutableListOf<OpenAiOAuthTarget>()
    val failures = mutableListOf<Throwable>()
    var dismissals = 0
    var admit = true
    var writeError: Throwable? = null
    var loginError: Throwable? = null
    var removeBody: suspend (String) -> Unit = {}
    var renameBody: suspend (String, String) -> Unit = { _, _ -> }

    override fun selectCredential(credentialId: String?): Boolean {
        writeError?.let { throw it }
        selectedWrites += credentialId
        return admit
    }

    override suspend fun renameCredential(id: String, label: String): CloudOpenAiCredentialSummary {
        renameBody(id, label)
        renames += id to label
        val existing = credentials.value.first { it.id == id }
        val updated = existing.copy(label = label)
        credentials.value = credentials.value.map { if (it.id == id) updated else it }
        return updated
    }

    override suspend fun remove(credentialId: String) {
        removed += credentialId
        removeBody(credentialId)
    }

    override fun openLogin(target: OpenAiOAuthTarget) {
        loginError?.let { throw it }
        loginTargets += target
    }

    override fun reportFailure(failure: Throwable) {
        failures += failure
        operationFailure.value = true
    }

    override fun dismissFailure() {
        dismissals++
        operationFailure.value = false
    }
}
