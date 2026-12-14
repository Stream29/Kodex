package io.github.stream29.kodex.app.settings.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
val accessSettingsViewModelTest by testSuite {
    test("metadata never includes the issued secret; dismissal, hiding and closing clear the modal") {
        runTest {
            val source = AccessSettingsSource()
            val vm = createAccessSettingsViewModel(source, backgroundScope, "https://kodex.example")
            val request = CreateAccessDeviceToken("Mobile", AccessDeviceRole.Frontend, expiresInDays = 14)
            vm.showPage()
            vm.showPage()
            assertEquals(1, source.tokenLists)

            var resets = 0
            vm.createToken(request) { resets++ }
            assertEquals(1, resets)
            val reveal = assertNotNull(vm.tokenReveal.value)
            assertEquals(AccessSettingsSource.issuedSecret, reveal.token)
            assertEquals("kodex config login --backend-url='https://kodex.example' --token='one-time-test-value'", reveal.command)
            assertEquals(listOf(request), source.created)
            assertEquals(listOf("Mobile"), vm.state.value.tokens?.map { it.label })
            assertFalse(vm.state.value.toString().contains(reveal.token))
            assertFalse(reveal.toString().contains(reveal.token))

            vm.dismissTokenReveal()
            vm.refresh()
            assertNull(vm.tokenReveal.value)
            vm.createToken(request)
            assertNotNull(vm.tokenReveal.value)
            vm.hidePage()
            assertNull(vm.tokenReveal.value)
            vm.showPage()
            assertNull(vm.tokenReveal.value)
            vm.createToken(request)
            assertNotNull(vm.tokenReveal.value)
            vm.close()
            assertNull(vm.tokenReveal.value)
            vm.showPage()
            vm.createToken(request)
            assertEquals(3, source.created.size)
        }
    }

    test("a create finishing after modal dismissal cannot disclose its plaintext or be issued twice") {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val source = AccessSettingsSource().apply { beforeCreate = { gate.await() } }
            val vm = createAccessSettingsViewModel(source, backgroundScope, null)
            try {
                vm.showPage()
                val request = CreateAccessDeviceToken("Workstation", AccessDeviceRole.Agent, "dev-1")
                vm.createToken(request)
                vm.createToken(request)
                assertTrue(vm.state.value.busy)
                vm.dismissTokenReveal()
                gate.complete(Unit)
                runCurrent()
                assertFalse(vm.state.value.busy)
                assertEquals(listOf(request), source.created)
                assertEquals(listOf("dev-1"), vm.state.value.tokens?.map { it.environmentId })
                assertNull(vm.tokenReveal.value)
            } finally { vm.close() }
        }
    }

    test("daemon snippets quote shell metacharacters and preserve exact option values") {
        val env = "worker's \$(pwd); \${HOME}"
        val token = "tok'`id`"
        val issued = IssuedAccessDeviceToken(
            AccessDeviceToken("id", "Node", AccessDeviceRole.Agent, env, AccessSettingsSource.now, null, null), token,
        )
        assertEquals(
            "kodex daemon register --backend-url='http://127.0.0.1:8080' --token='tok'\\''`id`'" +
                " --env-id='worker'\\''s \$(pwd); \${HOME}' --allow-insecure-local",
            accessTokenCommand("http://127.0.0.1:8080", issued),
        )
        assertContains(accessTokenCommand(null, issued), "--backend-url='<backend-url>'")
    }

    test("exact management actions refresh metadata, and password/registration errors stay redacted") {
        runTest {
            val source = AccessSettingsSource()
            val vm = createAccessSettingsViewModel(source, backgroundScope, null)
            try {
                vm.showPage()
                vm.createToken(CreateAccessDeviceToken("Node", AccessDeviceRole.Agent, "dev-1"))
                vm.dismissTokenReveal()
                vm.revokeToken("id-1")
                assertEquals(listOf("id-1"), source.revoked)
                assertNotNull(vm.state.value.tokens?.single()?.revokedAt)

                vm.registerPasskey(" Browser ") { label ->
                    source.passkeys += AccessPasskey("key-1", label, AccessSettingsSource.now, null)
                }
                assertEquals("Browser", vm.state.value.passkeys?.single()?.label)
                val passkeyListsBeforeDelete = source.passkeyLists
                vm.deletePasskey("key-1")
                assertEquals(listOf("key-1"), source.deleted)
                assertTrue(vm.state.value.passkeys.orEmpty().isEmpty())
                assertEquals(passkeyListsBeforeDelete, source.passkeyLists, "Successful passkey delete must remove locally with 0 refresh reads")
                vm.registerPasskey("Browser") { error("authenticator diagnostic with a sensitive value") }
                assertEquals("Could not confirm passkey registration. Refresh before retrying.", vm.state.value.error)

                val results = mutableListOf<String?>()
                source.changePassword = { _, _ -> AccessPasswordChangeResult.WrongPassword }
                vm.changePassword("old password", "replacement password", results::add)
                assertEquals("The current password is incorrect.", results.single())
                assertNull(vm.state.value.error)
                source.changePassword = { _, replacement -> error(replacement) }
                vm.changePassword("old password", "replacement password", results::add)
                assertFalse(assertNotNull(results.last()).contains("replacement password"))
                source.changePassword = { old, replacement ->
                    assertEquals(" old password ", old)
                    assertEquals(" replacement password ", replacement)
                    AccessPasswordChangeResult.Changed
                }
                vm.changePassword(" old password ", " replacement password ", results::add)
                assertNull(results.last())
                vm.logoutAllBrowsers()
                assertEquals(1, source.logoutCalls)
            } finally { vm.close() }
        }
    }

    test("metadata retains both read failures and token creation reports only safe reply diagnostics") {
        runTest {
            val source = AccessSettingsSource().apply {
                beforeListTokens = { error("device index is not reachable") }
                beforeListPasskeys = { error("passkey query timed out") }
            }
            val vm = createAccessSettingsViewModel(source, backgroundScope, null)
            try {
                vm.showPage()
                val diagnostic = assertNotNull(vm.state.value.error)
                assertContains(diagnostic, "device index is not reachable")
                assertContains(diagnostic, "passkey query timed out")
                assertNull(vm.state.value.tokens)
                assertNull(vm.state.value.passkeys)

                val request = CreateAccessDeviceToken("Node", AccessDeviceRole.Agent, "dev-1")
                source.beforeCreate = {
                    throw BusinessCallException(
                        BusinessCallFailure.Unconfirmed,
                        routeId = "G02",
                        detail = "Could not decode JSON response (HTTP 200); requestId=trace-1",
                        cause = IllegalArgumentException("raw response: ${AccessSettingsSource.issuedSecret}"),
                    )
                }
                vm.createToken(request)
                val decodeFailure = assertNotNull(vm.state.value.error)
                assertContains(decodeFailure, "Could not decode JSON response")
                assertContains(decodeFailure, "trace-1")
                assertFalse(decodeFailure.contains(AccessSettingsSource.issuedSecret))
                assertNull(vm.tokenReveal.value)

                source.beforeCreate = {
                    throw BusinessCallException(
                        BusinessCallFailure.Reported(BusinessError(BusinessErrorCode.INVALID_ACCESS_TARGET, "trace-2")),
                        routeId = "G02",
                    )
                }
                vm.createToken(request)
                assertContains(assertNotNull(vm.state.value.error), "HTTP 422 INVALID_ACCESS_TARGET requestId=trace-2")
            } finally { vm.close() }
        }
    }

    test("refresh loads tokens and passkeys concurrently with independent errors, delete removes locally, and hidePage retains loaded data") {
        runTest {
            val tokensEntered = CompletableDeferred<Unit>()
            val passkeysEntered = CompletableDeferred<Unit>()
            val tokensRelease = CompletableDeferred<Unit>()
            val passkeysRelease = CompletableDeferred<Unit>()
            val source = AccessSettingsSource().apply {
                passkeys += AccessPasskey("pk-1", "Laptop", AccessSettingsSource.now, null)
                passkeys += AccessPasskey("pk-2", "Backup", AccessSettingsSource.now, null)
                beforeListTokens = {
                    tokensEntered.complete(Unit)
                    tokensRelease.await()
                    error("tokens temporarily unreachable")
                }
                beforeListPasskeys = {
                    passkeysEntered.complete(Unit)
                    passkeysRelease.await()
                }
            }
            val vm = createAccessSettingsViewModel(source, backgroundScope, "https://kodex.example")
            try {
                vm.showPage()
                // Both reads must be in flight concurrently (1 RTT instead of 2 serial RTTs).
                assertTrue(tokensEntered.isCompleted, "Tokens read must start immediately")
                assertTrue(passkeysEntered.isCompleted, "Passkeys read must start concurrently without waiting for tokens")
                assertTrue(vm.state.value.refreshing)

                // Independent failure isolation: passkeys succeed even though tokens fail.
                passkeysRelease.complete(Unit)
                tokensRelease.complete(Unit)
                runCurrent()
                assertFalse(vm.state.value.refreshing)
                assertNull(vm.state.value.tokens)
                assertEquals(listOf("pk-1", "pk-2"), vm.state.value.passkeys?.map { it.id })
                val error = assertNotNull(vm.state.value.error)
                assertContains(error, "tokens temporarily unreachable")
                assertFalse(error.contains("passkeys", ignoreCase = true))

                // Successful second refresh loads both lists.
                source.beforeListTokens = {}
                source.beforeListPasskeys = {}
                vm.refresh()
                runCurrent()
                assertNull(vm.state.value.error)
                assertNotNull(vm.state.value.tokens)
                assertEquals(listOf("pk-1", "pk-2"), vm.state.value.passkeys?.map { it.id })

                // Successful passkey deletion updates locally with 0 listPasskeys reads.
                val listsBeforeDelete = source.passkeyLists
                vm.deletePasskey("pk-1")
                assertEquals(listOf("pk-2"), vm.state.value.passkeys?.map { it.id })
                assertEquals(listsBeforeDelete, source.passkeyLists)

                // Failed deletion (returns false) reconciles via listPasskeys and surfaces the error.
                vm.deletePasskey("missing-pk")
                assertEquals(listsBeforeDelete + 1, source.passkeyLists)
                assertContains(assertNotNull(vm.state.value.error), "not deleted")

                // Switching away (hidePage) retains loaded tokens/passkeys and clears transient state without reverting to null Loading.
                val reopenGate = CompletableDeferred<Unit>()
                source.beforeListTokens = { reopenGate.await() }
                source.beforeListPasskeys = { reopenGate.await() }
                vm.hidePage()
                assertFalse(vm.state.value.busy)
                assertFalse(vm.state.value.refreshing)
                assertNull(vm.state.value.error)
                assertNotNull(vm.state.value.tokens)
                assertEquals(listOf("pk-2"), vm.state.value.passkeys?.map { it.id })

                vm.showPage()
                assertTrue(vm.state.value.refreshing)
                assertNotNull(vm.state.value.tokens)
                assertEquals(listOf("pk-2"), vm.state.value.passkeys?.map { it.id })
                reopenGate.complete(Unit)
                runCurrent()
                assertFalse(vm.state.value.refreshing)
            } finally { vm.close() }
        }
    }
}

private class AccessSettingsSource : AccessSettingsDataSource {
    var tokenLists = 0
    var passkeyLists = 0
    var logoutCalls = 0
    val created = mutableListOf<CreateAccessDeviceToken>()
    val revoked = mutableListOf<String>()
    val deleted = mutableListOf<String>()
    val passkeys = mutableListOf<AccessPasskey>()
    private val tokens = mutableListOf<AccessDeviceToken>()
    var beforeCreate: suspend () -> Unit = {}
    var beforeListTokens: suspend () -> Unit = {}
    var beforeListPasskeys: suspend () -> Unit = {}
    var changePassword: (String, String) -> AccessPasswordChangeResult = { _, _ -> error("Unexpected password change") }

    override suspend fun listDeviceTokens(): List<AccessDeviceToken> {
        tokenLists++
        beforeListTokens()
        return tokens.toList()
    }

    override suspend fun createDeviceToken(request: CreateAccessDeviceToken): IssuedAccessDeviceToken {
        created += request
        beforeCreate()
        val metadata = AccessDeviceToken("id-${created.size}", request.label, request.role, request.environmentId, now, null, null)
        tokens += metadata
        return IssuedAccessDeviceToken(metadata, issuedSecret)
    }

    override suspend fun revokeDeviceToken(id: String): Boolean {
        revoked += id
        val index = tokens.indexOfFirst { it.id == id }
        if (index == -1) return false
        tokens[index] = tokens[index].copy(revokedAt = now)
        return true
    }

    override suspend fun listPasskeys(): List<AccessPasskey> {
        passkeyLists++
        beforeListPasskeys()
        return passkeys.toList()
    }

    override suspend fun deletePasskey(id: String): Boolean {
        deleted += id
        return passkeys.removeAll { it.id == id }
    }

    override suspend fun changePassword(request: ChangeAccessPassword): AccessPasswordChangeResult =
        changePassword(request.currentPassword, request.newPassword)

    override suspend fun logoutAllBrowserSessions() { logoutCalls++ }

    companion object {
        val now = Instant.parse("2026-12-03T00:00:00Z")
        const val issuedSecret = "one-time-test-value"
    }
}
