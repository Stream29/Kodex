@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.rpc.browser

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.smoke.FrontendFixtureSmoke
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.js.Promise
import kotlin.js.JsString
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

    @Test fun directoriesAndPostSse() = scenario { directoriesAndPostSse() }
    @Test fun droppedCommandReceipt() = scenario { droppedCommandReceipt(expectTransparentReplay = true) }
    @Test fun explicitCommands() = scenario { explicitCommands() }
    @Test fun stateRecoveryAndIsolation() = scenario { stateRecoveryAndIsolation() }
    @Test fun halfFrameAndOwnership() = scenario { halfFrameAndOwnership(multiplexed = true) }
    @Test fun structuredFailures() = scenario { structuredFailures() }

    @Test fun credentialTerminalStops() = runTest(timeout = 25.seconds) {
        withContext(Dispatchers.Default) {
            withCloudBrowserBusinessClient(fixtureProtocolVersion()) { client ->
                val first = CompletableDeferred<Unit>()
                val completion = async {
                    assertFailsWith<BusinessCallException> {
                        client.snapshots(
                            GlobalBusinessRoutes.getSessionGroupNonceFlow, Unit, BusinessRequests.SessionGroup("目录", "fixture"),
                        ).collect { first.complete(Unit) }
                    }.failure
                }
                first.await()
                logoutCloudSession(fixtureOrigin())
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
