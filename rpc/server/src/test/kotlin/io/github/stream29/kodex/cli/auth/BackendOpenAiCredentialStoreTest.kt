@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.auth

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialStatus
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.OpenAiAuthState
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiLoginAuthorization
import io.github.stream29.kodex.openai.OpenAiLoginError
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionPlan
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.server.GlobalOperationRejected
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlin.io.encoding.Base64
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

val backendOpenAiCredentialStoreTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("evaluation enforces NotSelected, explicit switch, orthogonal delete, and unique labels") {
        coroutineScope {
            val clock = MutableClock(Instant.parse("2026-12-04T00:00:00Z"))
            val selected = MutableStateFlow<String?>(null)
            val repo = InMemoryOpenAiCredentialRepository()
            val login = ControlledRefreshLoginClient()
            val store = BackendOpenAiCredentialStore(
                owner = this,
                repository = repo,
                selectedCredentialId = selected,
                loginClient = login,
                clock = clock,
                waitMaintenance = { awaitCancellation() },
            )
            try {
                store.start()
                assertEquals(OpenAiAuthState.Unavailable.NotSelected, store.state.value)

                val first = store.commitLogin(
                    OpenAiOAuthTarget.CreateNew("work"),
                    credentialTokens("acct-1", "work@example.com", "plus", "acc-1", "ref-1", clock.now() + 2.hours),
                )
                assertEquals(null, selected.value)
                assertEquals(OpenAiAuthState.Unavailable.NotSelected, store.state.value)
                assertEquals(1, store.credentials.value.size)

                // Duplicate label rejected on validation & rename
                val dupError = assertFailsWith<IllegalArgumentException> {
                    store.validateLoginTarget(OpenAiOAuthTarget.CreateNew("work"))
                }
                assertEquals(
                    BusinessErrorCode.CREDENTIAL_LABEL_CONFLICT,
                    assertIs<GlobalOperationRejected>(dupError.cause).code,
                )

                val second = store.commitLogin(
                    OpenAiOAuthTarget.CreateNew(null),
                    credentialTokens("acct-2", "personal@example.com", "pro", "acc-2", "ref-2", clock.now() + 2.hours),
                )
                assertEquals("personal@example.com", second.label)

                // Select first credential explicitly
                selected.value = first.id
                val auth1 = assertIs<OpenAiAuthState.Authenticated>(
                    store.state.first { it is OpenAiAuthState.Authenticated },
                )
                assertEquals(first.id, auth1.credentials.credentialId)
                assertEquals("acct-1", auth1.credentials.accountId)
                assertEquals("work@example.com", auth1.credentials.email)
                assertEquals(OpenAiSubscriptionPlan.Plus, auth1.credentials.planType)

                // Rename conflict and rename success preserve immutable ID and active binding
                val renameConflict = assertFailsWith<IllegalArgumentException> {
                    store.rename(first.id, "personal@example.com")
                }
                assertEquals(
                    BusinessErrorCode.CREDENTIAL_LABEL_CONFLICT,
                    assertIs<GlobalOperationRejected>(renameConflict.cause).code,
                )
                val renamed = store.rename(first.id, "work-primary")
                assertEquals(first.id, renamed.id)
                assertEquals("work-primary", renamed.label)

                // Deleting active credential degrades eval to CredentialsNotFound without deleting other credential
                store.remove(first.id)
                assertEquals(first.id, selected.value)
                assertEquals(
                    OpenAiAuthState.Unavailable.CredentialsNotFound,
                    store.state.first { it == OpenAiAuthState.Unavailable.CredentialsNotFound },
                )
                assertEquals(listOf(second.id), store.credentials.value.map { it.id })

                // Summaries contain no raw tokens
                val summaryText = store.credentials.value.single().toString()
                assertFalse("acc-2" in summaryText)
                assertFalse("ref-2" in summaryText)
            } finally {
                store.close()
            }
        }
    }

    test("concurrent relogin bumps generation and causes in-flight refresh CAS to be discarded") {
        coroutineScope {
            val clock = MutableClock(Instant.parse("2026-12-04T00:00:00Z"))
            val selected = MutableStateFlow<String?>(null)
            val repo = InMemoryOpenAiCredentialRepository()
            val login = ControlledRefreshLoginClient()
            val store = BackendOpenAiCredentialStore(
                owner = this,
                repository = repo,
                selectedCredentialId = selected,
                loginClient = login,
                clock = clock,
                waitMaintenance = { awaitCancellation() },
            )
            try {
                store.start()
                val cred = store.commitLogin(
                    OpenAiOAuthTarget.CreateNew("race"),
                    credentialTokens("acct-1", "a@example.com", "plus", "old-access", "old-refresh", clock.now()),
                )
                selected.value = cred.id

                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                login.onRefresh = {
                    entered.complete(Unit)
                    release.await()
                    OpenAiResult.Success(
                        OpenAiSubscriptionTokenRefresh(
                            accessToken = "stale-refresh-access",
                            refreshToken = "stale-refresh-token",
                        ),
                    )
                }

                val refreshJob = async { store.refreshAllDue() }
                entered.await()

                // Concurrent relogin advances generation while HTTP refresh is in flight.
                store.commitLogin(
                    OpenAiOAuthTarget.Relogin(cred.id),
                    credentialTokens("acct-1", "a@example.com", "pro", "relogin-access", "relogin-refresh", clock.now() + 2.hours),
                )
                release.complete(Unit)
                refreshJob.await()

                val latest = repo.findById(cred.id)!!
                assertTrue(latest.tokens.accessToken.endsWith(".relogin-access"))
                assertEquals("relogin-refresh", latest.tokens.refreshToken)
                assertEquals(1L, latest.generation)
                val auth = assertIs<OpenAiAuthState.Authenticated>(store.state.value)
                assertTrue(auth.credentials.accessToken.endsWith(".relogin-access"))
            } finally {
                store.close()
            }
        }
    }

    test("refresh failure preserves last tokens, reports RefreshFailed, and recovers on next refresh") {
        coroutineScope {
            val clock = MutableClock(Instant.parse("2026-12-04T00:00:00Z"))
            val selected = MutableStateFlow<String?>(null)
            val repo = InMemoryOpenAiCredentialRepository()
            val login = ControlledRefreshLoginClient()
            val store = BackendOpenAiCredentialStore(
                owner = this,
                repository = repo,
                selectedCredentialId = selected,
                loginClient = login,
                clock = clock,
                waitMaintenance = { awaitCancellation() },
            )
            try {
                store.start()
                val cred = store.commitLogin(
                    OpenAiOAuthTarget.CreateNew("transient"),
                    credentialTokens("acct-1", "a@example.com", "plus", "acc-0", "ref-0", clock.now()),
                )
                selected.value = cred.id

                login.onRefresh = { OpenAiResult.Failure(OpenAiLoginError(503, "upstream busy")) }
                store.refreshAllDue()

                val failedRow = repo.findById(cred.id)!!
                assertEquals(CloudOpenAiCredentialStatus.RefreshFailed, failedRow.status)
                assertTrue(failedRow.tokens.accessToken.endsWith(".acc-0"))
                assertEquals("ref-0", failedRow.tokens.refreshToken)
                assertEquals(OpenAiAuthState.Unavailable.RefreshFailed, store.state.value)

                login.onRefresh = {
                    OpenAiResult.Success(
                        OpenAiSubscriptionTokenRefresh(
                            accessToken = "recovered-access",
                            refreshToken = "recovered-refresh",
                        ),
                    )
                }
                store.refreshAllDue()

                val recoveredRow = repo.findById(cred.id)!!
                assertEquals(CloudOpenAiCredentialStatus.Active, recoveredRow.status)
                assertNull(recoveredRow.lastError)
                assertEquals("recovered-access", recoveredRow.tokens.accessToken)
                assertEquals(
                    "recovered-access",
                    assertIs<OpenAiAuthState.Authenticated>(store.state.value).credentials.accessToken,
                )
            } finally {
                store.close()
            }
        }
    }
}

private class MutableClock(var current: Instant) : Clock {
    override fun now(): Instant = current
}

private class ControlledRefreshLoginClient : OpenAiLoginClient {
    var onRefresh: suspend (String) -> OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = {
        OpenAiResult.Failure(OpenAiLoginError(500, "unexpected refresh"))
    }

    override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("Unused")
    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> = error("Unused")

    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = onRefresh(refreshToken)
}

private fun credentialTokens(
    accountId: String,
    email: String,
    plan: String,
    accessTokenSecret: String,
    refreshToken: String,
    expiresAt: Instant,
): OpenAiSubscriptionTokens {
    val idPayload = buildJsonObject {
        put("email", email)
        put("https://api.openai.com/auth", buildJsonObject {
            put("chatgpt_account_id", accountId)
            put("chatgpt_plan_type", plan)
        })
    }
    val accessPayload = buildJsonObject {
        put("exp", expiresAt.epochSeconds)
    }
    fun jwt(header: String, payload: String): String =
        Base64.UrlSafe.encode(header.encodeToByteArray()).trimEnd('=') + "." +
            Base64.UrlSafe.encode(payload.encodeToByteArray()).trimEnd('=') + ".sig"
    return OpenAiSubscriptionTokens(
        idToken = jwt("{}", idPayload.toString()),
        accessToken = jwt("""{"kid":"$accessTokenSecret"}""", accessPayload.toString()) + ".$accessTokenSecret",
        refreshToken = refreshToken,
        accountId = accountId,
    )
}
