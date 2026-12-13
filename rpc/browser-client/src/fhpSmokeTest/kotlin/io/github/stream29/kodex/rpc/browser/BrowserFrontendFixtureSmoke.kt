@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.rpc.browser

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.client.http.httpStatelessSessionBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.smoke.FrontendFixtureSmoke
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.js.JsAny
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

class BrowserFrontendFixtureSmoke {
    private fun scenario(run: suspend FrontendFixtureSmoke.() -> Unit) = runTest(timeout = 25.seconds) {
        // Real backoff/deadlines for a real network run, not a TestCoroutineScheduler advancing
        // to the timeout while Chrome is still waiting on Netty.
        withContext(Dispatchers.Default) {
            withCloudBrowserBusinessClient(fixtureProtocolVersion()) { client ->
                FrontendFixtureSmoke(client) { controlFixture(it).await().toString() }.run()
            }
        }
    }

    @Test fun directoriesAndCatalogSse() = scenario { directoriesAndCatalogSse() }
    @Test fun droppedCommandReceipt() = scenario { droppedCommandReceipt(expectTransparentReplay = true) }
    @Test fun explicitCommands() = scenario { explicitCommands() }
    @Test fun stateRecoveryAndIsolation() = scenario { stateRecoveryAndIsolation() }
    @Test fun halfFrameAndOwnership() = scenario { halfFrameAndOwnership() }
    @Test fun structuredFailures() = scenario { structuredFailures() }

    @Test fun credentialTerminalStops() = runTest(timeout = 25.seconds) {
        withContext(Dispatchers.Default) {
            withCloudBrowserBusinessClient(fixtureProtocolVersion()) { client ->
                val first = CompletableDeferred<Unit>()
                val completion = async {
                    assertFailsWith<BusinessCallException> {
                        httpStatelessSessionBusiness(client).observeSessionCatalog()
                            .collect { first.complete(Unit) }
                    }.failure
                }
                first.await()
                postCloudLogout(fixtureOrigin()).await()
                assertEquals(BusinessErrorCode.UNAUTHENTICATED, assertIs<BusinessCallFailure.Reported>(completion.await()).error.code)
                val newQuery = assertFailsWith<BusinessCallException> {
                    client.unary(GlobalBusinessRoutes.validateDirectory, Unit, DirectoryQuery(".", ".", "fixture"))
                }
                assertEquals(BusinessErrorCode.UNAUTHENTICATED, assertIs<BusinessCallFailure.Reported>(newQuery.failure).error.code)
            }
        }
    }
}

@JsFun("(command) => globalThis.fhpControl(command)")
private external fun controlFixture(command: String): Promise<JsString>

@JsFun("() => window.location.origin")
private external fun fixtureOrigin(): String

@JsFun("() => globalThis.fhpProtocolVersion")
private external fun fixtureProtocolVersion(): String

@JsFun("""(origin) => fetch(new URL('/api/v1/auth/logout', origin), {
    method: 'POST',
    mode: 'same-origin',
    credentials: 'same-origin',
    redirect: 'error',
    cache: 'no-store'
}).then(response => {
    if (!response.ok) throw new Error('Sign-out failed (HTTP ' + response.status + ').');
    return null;
})""")
private external fun postCloudLogout(origin: String): Promise<JsAny?>
