@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.mcp.contract.McpOAuthClient
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiDeviceCodeAuthorization
import io.github.stream29.kodex.openai.OpenAiDeviceCodeChallenge
import io.github.stream29.kodex.openai.OpenAiDeviceCodePoll
import io.github.stream29.kodex.openai.OpenAiLoginAuthorization
import io.github.stream29.kodex.openai.OpenAiLoginError
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptDeviceCodeWait
import io.github.stream29.kodex.rpc.models.OAuthAttemptFailureReason
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthAttemptTerminalRetention
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.OAuthAttemptProjection
import io.github.stream29.kodex.rpc.server.OAuthAttemptTiming
import io.github.stream29.kodex.rpc.server.OAuthDeadlineStage
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.ContentType
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.encoding.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val oauthDomainTest by testSuite(
    compartment = { CloudStorageConcurrentCompartment },
) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    val sharedRedis = testFixture { openCloudSharedRedis() } closeWith { closeAsync() }

    suspend fun withOAuthFixture(
        clock: Clock = Clock.System,
        timing: OAuthAttemptTiming = OAuthAttemptTiming(),
        storeTerminalRetention: Duration = OAuthAttemptTerminalRetention,
        beforePublish: suspend (OAuthAttemptProjection) -> Unit = {},
        awaitPublishReceipt: suspend (OAuthAttemptProjection, Long?) -> Long? = { _, r -> r },
        beforeRead: suspend (AttemptRef) -> Unit = {},
        block: suspend CoroutineScope.(OAuthDomainFixture) -> Unit,
    ) = withOAuthDomainFixture(
        adminPool = adminPool(),
        sharedRedis = sharedRedis(),
        clock = clock,
        timing = timing,
        storeTerminalRetention = storeTerminalRetention,
        beforePublish = beforePublish,
        awaitPublishReceipt = awaitPublishReceipt,
        beforeRead = beforeRead,
        block = block,
    )

    test("device code commit before observe, multiple observers, zero secrets in Redis, CreateNew auto-binds defaults, and operator-only enforcement") {
        withTimeout(60.seconds) {
            withOAuthFixture { fix ->
                val target = OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("work"))
                var createdId = ""
                fix.business { g ->
                    val started = g.startOAuthAttempt(target)
                    val challenge = assertIs<OAuthChallenge.DeviceCode>(started.challenge)
                    assertEquals("https://auth.openai.com/codex/device", challenge.verificationUrl)

                    val authCode = "secret-auth-code-${UUID.randomUUID()}"
                    fix.login.sendNextPoll(
                        OpenAiResult.Success(
                            OpenAiDeviceCodePoll.Authorized(
                                OpenAiDeviceCodeAuthorization(authCode, "secret-chal", "secret-verif"),
                            ),
                        ),
                    )
                    withTimeout(10.seconds) {
                        while (g.listProviders().isEmpty()) delay(20)
                    }
                    val created = g.listProviders().single()
                    createdId = created.id
                    assertEquals("work", created.label)
                    assertEquals(createdId, assertIs<AgentProviderSelection.Responses>(g.getSettings().newSession.providerConfig).providerId)

                    // Multiple independent observers read the same non-consumed Committed state.
                    val firstRead = g.getOAuthAttempt(started.ref)
                    assertEquals(OAuthAttemptState.Committed, firstRead)

                    val observedByTwo = coroutineScope {
                        val obsA = async { fix.business { it.observeOAuthAttempt(started.ref).toList() } }
                        val obsB = async { fix.business { it.observeOAuthAttempt(started.ref).toList() } }
                        obsA.await() to obsB.await()
                    }
                    assertEquals(listOf<OAuthAttemptState>(OAuthAttemptState.Committed), observedByTwo.first)
                    assertEquals(listOf<OAuthAttemptState>(OAuthAttemptState.Committed), observedByTwo.second)

                    // Inspect Redis directly: terminal TTL <= 5m and ZERO secrets or device_code challenge details stored.
                    fix.assertNoSecretsInRedis(
                        forbiddenFragments = listOf(
                            challenge.verificationUrl,
                            challenge.userCode,
                            "secret-device-auth-id",
                            "secret-chal",
                            "secret-verif",
                            authCode,
                            "secret-access-token",
                            "secret-refresh-token",
                            "secret-id-token",
                            "secret-account-id",
                        ),
                    )
                    val pttl = fix.keyPttlMs(started.ref)
                    assertTrue(pttl in 1L..OAuthAttemptTerminalRetention.inWholeMilliseconds)

                    // Unknown valid ref returns 410 OAUTH_RESULT_UNAVAILABLE.
                    val missingRef = AttemptRef("BBBBBBBBBBBBBBBBBBBBBA")
                    fix.assertReported(BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE) { g.getOAuthAttempt(missingRef) }
                    fix.assertReported(BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE) { g.observeOAuthAttempt(missingRef).first() }

                    // Relogin updates existing credential orthogonally.
                    val reloginStarted = g.startOAuthAttempt(OAuthTarget.OpenAi(OpenAiOAuthTarget.Relogin(createdId)))
                    assertIs<OAuthChallenge.DeviceCode>(reloginStarted.challenge)
                    val observed = async { g.observeOAuthAttempt(reloginStarted.ref).toList() }
                    fix.login.sendNextPoll(
                        OpenAiResult.Success(
                            OpenAiDeviceCodePoll.Authorized(
                                OpenAiDeviceCodeAuthorization("code-relogin", "chal-r", "verif-r"),
                            ),
                        ),
                    )
                    assertEquals(OAuthAttemptState.Committed, observed.await().last())
                    val genAfterRelogin = g.listProviders().single { it.id == createdId }.generation
                    val renamed = g.updateProvider(UpdateProviderRequest(id = createdId, expectedGeneration = genAfterRelogin, label = "work-primary"))
                    assertEquals(createdId, renamed.id)
                    assertEquals("work-primary", renamed.label)

                    g.getProvidersFlow().first { providers -> providers.any { it.id == createdId && it.label == "work-primary" } }
                }

                fix.business(fix.fixture.cli.plaintextToken) { cli ->
                    val missing = AttemptRef("AAAAAAAAAAAAAAAAAAAAAA")
                    fix.assertReported(BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE) {
                        cli.getOAuthAttempt(missing)
                    }
                    fix.assertReported(BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE) {
                        cli.observeOAuthAttempt(missing).first()
                    }
                    val listedBeforeCliRename = cli.listProviders().single { it.id == createdId }
                    assertEquals("work-primary", listedBeforeCliRename.label)
                    assertEquals(
                        "cli-renamed",
                        cli.updateProvider(
                            UpdateProviderRequest(
                                id = createdId,
                                expectedGeneration = listedBeforeCliRename.generation,
                                label = "cli-renamed",
                            ),
                        ).label,
                    )
                }
            }
        }
    }

    test("lost Processing receipt never duplicates exchange, and Redis failure after commit preserves Committed") {
        withTimeout(60.seconds) {
            val dropProcessingReceipt = AtomicBoolean(true)
            val failCommittedWrite = AtomicBoolean(false)
            val failReads = AtomicBoolean(false)
            withOAuthFixture(
                beforePublish = { projection ->
                    if (projection.state == OAuthAttemptState.Committed && failCommittedWrite.get()) {
                        throw IOException("simulated redis outage on commit publish")
                    }
                },
                awaitPublishReceipt = { projection, receipt ->
                    if (projection.state == OAuthAttemptState.Processing && dropProcessingReceipt.compareAndSet(true, false)) {
                        null
                    } else {
                        receipt
                    }
                },
                beforeRead = {
                    if (failReads.get()) throw IOException("simulated redis outage on read")
                },
            ) { fix ->
                val target = OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("receipt"))
                fix.login.exchangeGate = CompletableDeferred()
                fix.business { g ->
                    val started = g.startOAuthAttempt(target)
                    val firstObserved = CompletableDeferred<Unit>()
                    val states = mutableListOf<OAuthAttemptState>()
                    val observer = async {
                        g.observeOAuthAttempt(started.ref).collect { s ->
                            states.add(s)
                            if (s == OAuthAttemptState.WaitingForCallback) firstObserved.complete(Unit)
                        }
                    }
                    firstObserved.await()

                    // Drop Processing receipt AND simulate Redis outage when Committed is published.
                    failCommittedWrite.set(true)
                    fix.login.sendNextPoll(
                        OpenAiResult.Success(
                            OpenAiDeviceCodePoll.Authorized(
                                OpenAiDeviceCodeAuthorization("code-receipt-loss", "chal", "verif"),
                            ),
                        ),
                    )
                    fix.login.exchangeEntered.await()
                    assertEquals(1, fix.login.exchangeCalls.get())
                    fix.login.exchangeGate!!.complete(Unit)

                    // Wait until provider is committed in Postgres despite Redis outage on Committed publish.
                    withTimeout(10.seconds) {
                        while (g.listProviders().isEmpty()) delay(20)
                    }
                    assertEquals(1, fix.login.exchangeCalls.get())

                    // While Redis is unreadable, GET reports 503 UNAVAILABLE (never 410 or Failed).
                    failReads.set(true)
                    fix.assertReported(BusinessErrorCode.UNAVAILABLE) { g.getOAuthAttempt(started.ref) }

                    // Recover Redis: surviving owner republishes Committed and never claims Failed/Cancelled!
                    failCommittedWrite.set(false)
                    failReads.set(false)
                    assertEquals(OAuthAttemptState.Committed, g.getOAuthAttempt(started.ref))
                    observer.await()
                    assertEquals(OAuthAttemptState.Committed, states.last())
                    assertEquals(1, fix.login.exchangeCalls.get())
                }
            }
        }
    }

    test("owner exit or replacement stops reporting Processing and resolves to OutcomeUnknown then 410") {
        withTimeout(60.seconds) {
            val sharedClock = MutableClock(Instant.fromEpochMilliseconds(1_700_000_000_000L))
            withIsolatedOAuthStorage(adminPool(), sharedRedis(), clock = sharedClock) { f ->
                val loginA = ControlledOpenAiLogin()
                var capturedRef: AttemptRef? = null
                withOAuthServerOnFixture(f, clock = sharedClock, login = loginA) { serverA ->
                    loginA.exchangeGate = CompletableDeferred()
                    serverA.business { g ->
                        val started = g.startOAuthAttempt(OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("owner-stop")))
                        capturedRef = started.ref
                        loginA.sendNextPoll(
                            OpenAiResult.Success(
                                OpenAiDeviceCodePoll.Authorized(
                                    OpenAiDeviceCodeAuthorization("code-before-stop", "chal", "verif"),
                                ),
                            ),
                        )
                        loginA.exchangeEntered.await()
                        withTimeout(5.seconds) {
                            while (g.getOAuthAttempt(started.ref) != OAuthAttemptState.Processing) delay(15)
                        }
                    }
                }
                val ref = assertNotNull(capturedRef)
                withOAuthServerOnFixture(f, clock = sharedClock) { serverB ->
                    serverB.business { g ->
                        assertEquals(OAuthAttemptState.OutcomeUnknown, g.getOAuthAttempt(ref))
                        assertEquals(listOf<OAuthAttemptState>(OAuthAttemptState.OutcomeUnknown), g.observeOAuthAttempt(ref).toList())

                        sharedClock.advanceBy(8.minutes)
                        serverB.assertReported(BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE) { g.getOAuthAttempt(ref) }
                    }
                }
            }
        }
    }

    test("target retry while cleanup in flight returns OAUTH_BUSY, and target delete rejects late relogin commit without resurrecting row") {
        withTimeout(60.seconds) {
            withOAuthFixture { fix ->
                fix.business { g ->
                    val createStart = g.startOAuthAttempt(OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("delete-race")))
                    fix.login.sendNextPoll(
                        OpenAiResult.Success(
                            OpenAiDeviceCodePoll.Authorized(
                                OpenAiDeviceCodeAuthorization("code-seed", "chal-s", "verif-s"),
                            ),
                        ),
                    )
                    withTimeout(10.seconds) {
                        while (g.getOAuthAttempt(createStart.ref) != OAuthAttemptState.Committed) delay(15)
                    }
                    val targetCred = g.listProviders().single()
                    val reloginTarget = OAuthTarget.OpenAi(OpenAiOAuthTarget.Relogin(targetCred.id))

                    fix.login.reset()
                    val cleanupGate = CompletableDeferred<Unit>()
                    fix.login.exchangeGate = CompletableDeferred()
                    fix.login.ignoreCancellationAndCleanupGate = cleanupGate

                    val reloginStart = g.startOAuthAttempt(reloginTarget)
                    fix.login.sendNextPoll(
                        OpenAiResult.Success(
                            OpenAiDeviceCodePoll.Authorized(
                                OpenAiDeviceCodeAuthorization("code-late-write", "chal-l", "verif-l"),
                            ),
                        ),
                    )
                    fix.login.exchangeEntered.await()

                    // Delete the provider (G92) while relogin exchange is still running and ignoring cancellation!
                    val removal = async { g.deleteProvider(targetCred.id) }
                    fix.login.exchangeGate!!.complete(Unit)

                    // While cleanup is blocked in finally, retrying the same relogin target MUST get OAUTH_BUSY (409).
                    fix.assertReported(BusinessErrorCode.OAUTH_BUSY) { g.startOAuthAttempt(reloginTarget) }

                    // Release cleanup gate: late commitRelogin finds zero rows and MUST NOT resurrect deleted provider!
                    cleanupGate.complete(Unit)
                    removal.await()
                    assertTrue(g.listProviders().isEmpty())

                    // Wait for target slot retirement -> relogin to deleted ID now fails with CREDENTIAL_NOT_FOUND.
                    withTimeout(5.seconds) {
                        while (true) {
                            try {
                                g.startOAuthAttempt(reloginTarget)
                                delay(20)
                            } catch (e: BusinessCallException) {
                                val reported = (e.failure as? BusinessCallFailure.Reported)?.error?.code
                                when (reported) {
                                    BusinessErrorCode.OAUTH_BUSY -> delay(20)
                                    BusinessErrorCode.CREDENTIAL_NOT_FOUND -> break
                                    else -> throw e
                                }
                            }
                        }
                    }

                    // Fresh CreateNew attempt succeeds cleanly and old ref cancel does not affect it.
                    fix.login.reset()
                    val restarted = g.startOAuthAttempt(OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("fresh-after-delete")))
                    g.cancelOAuthAttempt(reloginStart.ref)
                    assertEquals(OAuthAttemptState.WaitingForCallback, g.getOAuthAttempt(restarted.ref))
                    g.cancelOAuthAttempt(restarted.ref)
                }
            }
        }
    }

    test("MCP logout while authorizing/cleaning returns OAUTH_BUSY and settings removal cancels MCP attempt") {
        withTimeout(60.seconds) {
            withMockMcpOAuthServer { mcpServer ->
                withOAuthFixture { fix ->
                    fix.business { g ->
                        val callbackUri = "${fix.baseUrl}$CloudMcpOAuthCallbackPath"
                        val current = g.getSettings()
                        val mcpConfig = McpServerConfiguration.StreamableHttp(
                            url = "${mcpServer.origin}/mcp",
                            enabled = false,
                            oauth = McpOAuthConfiguration.Uninitialized(
                                McpOAuthClient(
                                    clientId = "fixture-mcp-client",
                                    redirectUri = callbackUri,
                                    authorizationEndpoint = "${mcpServer.origin}/authorize",
                                    tokenEndpoint = "${mcpServer.origin}/token",
                                ),
                            ),
                        )
                        assertTrue(g.compareAndSetSettings(current, current.copy(mcpServers = mapOf("mcp-one" to mcpConfig))))

                        val target = OAuthTarget.Mcp("mcp-one")
                        val started = g.startOAuthAttempt(target)
                        fix.assertReported(BusinessErrorCode.OAUTH_BUSY) { g.logoutMcpServer("mcp-one") }

                        val afterAdd = g.getSettings()
                        assertTrue(g.compareAndSetSettings(afterAdd, afterAdd.copy(mcpServers = emptyMap())))
                        withTimeout(5.seconds) {
                            while (g.getOAuthAttempt(started.ref) != OAuthAttemptState.Cancelled) delay(20)
                        }
                    }
                }
            }
        }
    }

    test("deadlines (15m device code wait, 105s+15s processing, 5m terminal), releasePending race, and explicit cancel stop polling") {
        withTimeout(60.seconds) {
            val clock = MutableClock(Instant.fromEpochMilliseconds(1_700_000_000_000L))
            val deadlines = DeadlineGate()
            withOAuthFixture(
                clock = clock,
                timing = OAuthAttemptTiming(
                    deviceCodePollWait = { _ -> awaitCancellation() },
                    awaitDeadline = deadlines::await,
                ),
            ) { fix ->
                val target = OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("deadlines"))
                fix.business { g ->
                    // 1. Device Code 15m wait expiry -> Expired, stops polling, 5m retention -> 410.
                    val expStart = g.startOAuthAttempt(target)
                    val waitGate = deadlines.take(OAuthDeadlineStage.PrepareAndWait)
                    val initialPttl = fix.keyPttlMs(expStart.ref)
                    assertTrue(initialPttl > 10.minutes.inWholeMilliseconds)

                    clock.advanceBy(OAuthAttemptDeviceCodeWait + 1.seconds)
                    waitGate.complete(Unit)
                    withTimeout(5.seconds) {
                        while (g.getOAuthAttempt(expStart.ref) != OAuthAttemptState.Expired) delay(15)
                    }
                    fix.login.pollCancelled.await()
                    val pollsAtExpiry = fix.login.pollCalls.get()
                    delay(50)
                    assertEquals(pollsAtExpiry, fix.login.pollCalls.get())
                    val termPttl = fix.keyPttlMs(expStart.ref)
                    assertTrue(termPttl in 1L..OAuthAttemptTerminalRetention.inWholeMilliseconds)

                    clock.advanceBy(OAuthAttemptTerminalRetention + 1.seconds)
                    fix.assertReported(BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE) { g.getOAuthAttempt(expStart.ref) }

                    // 2. releasePending wins during polling -> Cancelled, polling stops without exchange.
                    fix.login.reset()
                    val relStart = g.startOAuthAttempt(target)
                    fix.login.pollEntered.await()
                    g.releasePendingOAuthAttempt(relStart.ref)
                    assertEquals(OAuthAttemptState.Cancelled, g.getOAuthAttempt(relStart.ref))
                    fix.login.pollCancelled.await()
                    assertEquals(0, fix.login.exchangeCalls.get())

                    // 3. Poll authorizes before releasePending -> releasePending is no-op, commits once.
                    fix.login.reset()
                    fix.login.exchangeGate = CompletableDeferred()
                    val raceStart = g.startOAuthAttempt(target)
                    fix.login.sendNextPoll(
                        OpenAiResult.Success(
                            OpenAiDeviceCodePoll.Authorized(
                                OpenAiDeviceCodeAuthorization("code-race-win", "chal-w", "verif-w"),
                            ),
                        ),
                    )
                    fix.login.exchangeEntered.await()
                    g.releasePendingOAuthAttempt(raceStart.ref)
                    fix.login.exchangeGate!!.complete(Unit)
                    withTimeout(5.seconds) {
                        while (g.getOAuthAttempt(raceStart.ref) != OAuthAttemptState.Committed) delay(15)
                    }
                    assertEquals(1, g.listProviders().size)

                    // 4. Explicit cancel during Processing before persistence -> Cancelled.
                    fix.login.reset()
                    fix.login.exchangeGate = CompletableDeferred()
                    val cancelStart = g.startOAuthAttempt(OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("cancel-proc")))
                    fix.login.sendNextPoll(
                        OpenAiResult.Success(
                            OpenAiDeviceCodePoll.Authorized(
                                OpenAiDeviceCodeAuthorization("code-cancel-processing", "chal-c", "verif-c"),
                            ),
                        ),
                    )
                    fix.login.exchangeEntered.await()
                    g.cancelOAuthAttempt(cancelStart.ref)
                    withTimeout(5.seconds) {
                        while (g.getOAuthAttempt(cancelStart.ref) != OAuthAttemptState.Cancelled) delay(15)
                    }

                    // 5. Processing 105s timeout + 15s cleanup reserve -> OutcomeUnknown at 120s, target stays OAUTH_BUSY until cleanup ends.
                    fix.login.reset()
                    val stuckGate = CompletableDeferred<Unit>()
                    val stuckCleanup = CompletableDeferred<Unit>()
                    try {
                        fix.login.exchangeGate = stuckGate
                        fix.login.ignoreCancellationAndCleanupGate = stuckCleanup
                        val busyTarget = OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("timeout-proc"))
                        val timeoutStart = g.startOAuthAttempt(busyTarget)
                        fix.login.sendNextPoll(
                            OpenAiResult.Success(
                                OpenAiDeviceCodePoll.Authorized(
                                    OpenAiDeviceCodeAuthorization("code-105s-timeout", "chal-t", "verif-t"),
                                ),
                            ),
                        )
                        fix.login.exchangeEntered.await()

                        val exchangeGate = deadlines.take(OAuthDeadlineStage.ExchangeAndPersist)
                        clock.advanceBy(105.seconds)
                        exchangeGate.complete(Unit)
                        val reserveGate = deadlines.take(OAuthDeadlineStage.CleanupReserve)
                        clock.advanceBy(15.seconds)
                        reserveGate.complete(Unit)

                        withTimeout(5.seconds) {
                            while (g.getOAuthAttempt(timeoutStart.ref) != OAuthAttemptState.OutcomeUnknown) delay(15)
                        }
                        fix.assertReported(BusinessErrorCode.OAUTH_BUSY) { g.startOAuthAttempt(busyTarget) }
                    } finally {
                        stuckGate.complete(Unit)
                        stuckCleanup.complete(Unit)
                    }
                }
            }
        }
    }

    test("real Redis TTL auto-eviction, device code provider_denied, and invalid MCP target") {
        withTimeout(60.seconds) {
            withOAuthFixture(
                timing = OAuthAttemptTiming(terminalRetention = 300.milliseconds),
                storeTerminalRetention = 300.milliseconds,
            ) { fix ->
                fix.business { g ->
                    fix.assertReported(BusinessErrorCode.INVALID_OAUTH_TARGET) {
                        g.startOAuthAttempt(OAuthTarget.Mcp("missing-server"))
                    }
                    assertFailsWith<IllegalArgumentException> {
                        OAuthTarget.Mcp("   ")
                    }

                    val deniedStart = g.startOAuthAttempt(OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew("denied")))
                    fix.login.sendNextPoll(OpenAiResult.Failure(OpenAiLoginError(401, "access_denied")))
                    withTimeout(5.seconds) {
                        while (g.getOAuthAttempt(deniedStart.ref) !is OAuthAttemptState.Failed) delay(15)
                    }
                    assertEquals(
                        OAuthAttemptState.Failed(OAuthAttemptFailureReason.ProviderDenied),
                        g.getOAuthAttempt(deniedStart.ref),
                    )
                    assertEquals(0, fix.login.exchangeCalls.get())

                    withTimeout(5.seconds) {
                        while (true) {
                            try {
                                g.getOAuthAttempt(deniedStart.ref)
                                delay(50)
                            } catch (e: BusinessCallException) {
                                val code = (e.failure as? BusinessCallFailure.Reported)?.error?.code
                                if (code == BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE) break else throw e
                            }
                        }
                    }
                }
            }
        }
    }
}

private class OAuthStorageHolder(
    val database: PostgresDatabase,
    val redis: SharedRedisClient,
    val namespaces: CloudRedisNamespaces,
    val tempDir: File,
    val tokens: PostgresDeviceTokenStore,
    val registry: AgentCliCredentialRegistry,
    val operator: IssuedDeviceToken,
    val cli: IssuedAgentCliCredential,
    val liveHost: AtomicReference<AgentCliHostKey?>,
)

private suspend fun withIsolatedOAuthStorage(
    adminPool: CloudPostgresAdminPool,
    sharedRedis: CloudSharedRedisFixture,
    clock: Clock = Clock.System,
    block: suspend (OAuthStorageHolder) -> Unit,
) {
    withIsolatedCloudStorage(
        adminPool = adminPool,
        sharedRedis = sharedRedis,
        prefix = "oauth",
        enableReadOnlyPool = false,
        maxAppPoolSize = 4,
    ) { lease ->
        val tokens = PostgresDeviceTokenStore(lease.database, clock)
        val registry = AgentCliCredentialRegistry(clock)
        val operator = tokens.createToken("oauth-operator")
        val host = AgentCliHostKey(FixtureAgent, "oauth-invocation", EnvironmentId("fixture"), ConnectionGeneration(1))
        val cli = registry.issue(host)
        block(
            OAuthStorageHolder(
                database = lease.database,
                redis = lease.redis,
                namespaces = lease.namespaces,
                tempDir = lease.tempDir,
                tokens = tokens,
                registry = registry,
                operator = operator,
                cli = cli,
                liveHost = AtomicReference(host),
            ),
        )
    }
}

private suspend fun withOAuthDomainFixture(
    adminPool: CloudPostgresAdminPool,
    sharedRedis: CloudSharedRedisFixture,
    clock: Clock = Clock.System,
    timing: OAuthAttemptTiming = OAuthAttemptTiming(),
    storeTerminalRetention: Duration = OAuthAttemptTerminalRetention,
    beforePublish: suspend (OAuthAttemptProjection) -> Unit = {},
    awaitPublishReceipt: suspend (OAuthAttemptProjection, Long?) -> Long? = { _, r -> r },
    beforeRead: suspend (AttemptRef) -> Unit = {},
    block: suspend CoroutineScope.(OAuthDomainFixture) -> Unit,
) {
    withIsolatedOAuthStorage(adminPool, sharedRedis, clock = clock) { f ->
        withOAuthServerOnFixture(
            fixture = f,
            clock = clock,
            timing = timing,
            storeTerminalRetention = storeTerminalRetention,
            beforePublish = beforePublish,
            awaitPublishReceipt = awaitPublishReceipt,
            beforeRead = beforeRead,
            block = block,
        )
    }
}

private suspend fun withOAuthServerOnFixture(
    fixture: OAuthStorageHolder,
    clock: Clock = Clock.System,
    timing: OAuthAttemptTiming = OAuthAttemptTiming(),
    storeTerminalRetention: Duration = OAuthAttemptTerminalRetention,
    login: ControlledOpenAiLogin = ControlledOpenAiLogin(),
    beforePublish: suspend (OAuthAttemptProjection) -> Unit = {},
    awaitPublishReceipt: suspend (OAuthAttemptProjection, Long?) -> Long? = { _, r -> r },
    beforeRead: suspend (AttemptRef) -> Unit = {},
    block: suspend CoroutineScope.(OAuthDomainFixture) -> Unit,
) = coroutineScope {
    val namespace = fixture.namespaces.commandAdmissionNamespace
    val serverDir = File(fixture.tempDir, "srv-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
    val cert = createLoopbackTlsCert(serverDir, "oauth")
    val loadedTls = loadPemKeyStore(cert.tlsConfig)
    val trustManager = loadTrustingTrustManager(cert.certFile)
    val sslContext = loadTrustingSslContext(cert.certFile)
    val oauthHub = CloudOAuthCallbackHub()
    val bridge = CloudEnvironmentRuntimeBridge(dispatcher = fixture.database.ioDispatcher, sharedRedis = fixture.redis)
    val serverConfig = fixture.namespaces.serverConfig(tls = cert.tlsConfig)
    val proxies = validateTransportConfig(serverConfig)
    val adminStore = CloudAdminStore(fixture.database)
    val passwordAuth = CloudPasswordAuth(adminStore, null)
    val hub = EnvironmentConnectionHub(fixture.tokens, serverConfig.environmentHub, { "" }, agentCliRegistry = fixture.registry)
    val passkeyAuth = CloudPasskeyAuth(adminStore, CloudPasskeyStore(fixture.database), fixture.tokens, hub.backendInstanceId)
    val subscriptions = CloudBusinessSubscriptions(this, serverConfig, clock)
    val access = CloudAccessOperationsImpl(
        fixture.tokens, passkeyAuth.store, adminStore, passwordAuth, "oauth-fixture", subscriptions::revokeDevice,
    )
    val admission = CloudCommandAdmission(fixture.redis, namespace)
    val authentication = CloudBusinessAuthentication(
        TestBusinessProtocolVersion, serverConfig, proxies, fixture.database, fixture.tokens, fixture.registry,
    ) { key -> key == fixture.liveHost.get() }
    val store = RedisOAuthAttemptStore(
        redis = fixture.redis,
        namespace = namespace,
        clock = clock,
        terminalRetention = storeTerminalRetention,
        physicalGrace = OAuthAttemptTerminalRetention,
        fallbackPollInterval = 150.milliseconds,
        beforePublish = beforePublish,
        awaitPublishReceipt = awaitPublishReceipt,
        beforeRead = beforeRead,
    )
    var liveBaseUrl = ""
    try {
        withBackendServicesWithPersistence(
            home = Path(File(serverDir, "home").absolutePath),
            codexHome = Path(File(serverDir, "codex").absolutePath),
            agentsHome = Path(File(serverDir, "agents").absolutePath),
            defaults = defaultBackendSettings().copy(sessionTitle = SessionTitleSettings()),
            createLoginClient = { login },
            createClient = { mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList())) } } },
            turnStore = InMemoryTurnStore(),
            clock = clock,
            oauthCandidates = { target -> oauthHub.candidateRedirectUris(liveBaseUrl, target) },
            openOAuthListener = { scope, target, candidates -> oauthHub.openListener(scope, target, candidates) },
            oauthTiming = timing,
            providerRepository = PostgresProviderRepository(fixture.database),
            createPersistence = { owner, deps, adm ->
                createPostgresBackendPersistence(owner, fixture.database, deps, adm, environmentBridge = bridge)
            },
        ) { services ->
            val netty = embeddedServer(Jetty, configure = {
                configureCloudJetty(enableHttp2 = true)
                sslConnector(
                    keyStore = loadedTls.keyStore,
                    keyAlias = loadedTls.keyAlias,
                    keyStorePassword = { loadedTls.keyStorePassword },
                    privateKeyPassword = { loadedTls.privateKeyPassword },
                ) {
                    host = "127.0.0.1"
                    port = 0
                }
            }) {
                installTrustedForwardedHeaders(proxies)
                installCloudJsonAndStatusPages()
                installCloudCallObservabilityAndCompression()
                installCloudSecurityAndAuthPlugins(serverConfig, proxies, fixture.database, fixture.tokens, fixture.registry)
                routing {
                    installCloudHttpRoutes(
                        protocolVersion = TestBusinessProtocolVersion,
                        config = serverConfig,
                        trustedProxies = proxies,
                        database = fixture.database,
                        tokenStore = fixture.tokens,
                        agentCliRegistry = fixture.registry,
                        adminStore = adminStore,
                        passwordAuth = passwordAuth,
                        passkeyAuth = passkeyAuth,
                        deviceAuth = CloudDeviceAuth(),
                        activeHub = hub,
                        oauthCallbackHub = oauthHub,
                        onBrowserSessionRevoked = subscriptions::revokeBrowser,
                        checkRedisReady = { true },
                        checkTurnWakeupWorkerReady = { true },
                    )
                    installCloudBusinessRoutes(
                        authentication = authentication,
                        subscriptions = subscriptions,
                        commandAdmission = admission,
                        access = { access },
                    ) {
                        registerGlobalDomains(services)
                        registerOAuthDomains(services, store)
                    }
                }
            }
            netty.startSuspend(wait = false)
            liveBaseUrl = "https://127.0.0.1:${netty.engine.resolvedConnectors().single().port}"
            HttpClient(OkHttp) {
                engine {
                    config { sslSocketFactory(sslContext.socketFactory, trustManager) }
                }
            }.use { http ->
                try {
                    block(
                        OAuthDomainFixture(
                            fixture = fixture,
                            services = services,
                            subscriptions = subscriptions,
                            store = store,
                            login = login,
                            baseUrl = liveBaseUrl,
                            namespace = namespace,
                            sslContext = sslContext,
                            trustManager = trustManager,
                        ),
                    )
                } finally {
                    withContext(NonCancellable) {
                        subscriptions.stop()
                        netty.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000)
                    }
                }
            }
        }
    } finally {
        withContext(NonCancellable) {
            store.close()
            serverDir.deleteRecursively()
        }
    }
}

private class OAuthDomainFixture(
    val fixture: OAuthStorageHolder,
    val services: BackendServices,
    val subscriptions: CloudBusinessSubscriptions,
    val store: RedisOAuthAttemptStore,
    val login: ControlledOpenAiLogin,
    val baseUrl: String,
    private val namespace: String,
    private val sslContext: javax.net.ssl.SSLContext,
    private val trustManager: javax.net.ssl.X509TrustManager,
) {
    suspend fun <R> business(
        token: String = fixture.operator.plaintextToken,
        block: suspend CoroutineScope.(GlobalBusiness) -> R,
    ): R = withBearerBusinessHttpClient(
        baseUrl,
        token,
        TestBusinessProtocolVersion,
        { cfg ->
            HttpClient(OkHttp) {
                cfg(this)
                engine { config { sslSocketFactory(sslContext.socketFactory, trustManager) } }
            }
        },
    ) { client ->
        block(httpGlobalBusiness(client, httpOAuthAttemptBusiness(client)))
    }

    suspend fun keyPttlMs(ref: AttemptRef): Long {
        fixture.redis.connectStrings().use { conn ->
            return conn.async().pttl(store.attemptKey(ref)).awaitRedisCancellable()
        }
    }

    suspend fun assertNoSecretsInRedis(forbiddenFragments: List<String>) {
        fixture.redis.connectStrings().use { conn ->
            val keys = conn.async().keys("$OAuthAttemptRedisRoot:$namespace:*").awaitRedisCancellable()
            assertTrue(keys.isNotEmpty())
            for (key in keys) {
                for (fragment in forbiddenFragments) {
                    assertFalse(fragment in key, "Redis key leaked secret fragment")
                }
                val fields = conn.async().hgetall(key).awaitRedisCancellable()
                for ((field, value) in fields) {
                    for (fragment in forbiddenFragments) {
                        assertFalse(fragment in field || fragment in value, "Redis field leaked secret fragment")
                    }
                }
            }
        }
    }

    suspend inline fun assertReported(code: BusinessErrorCode, call: () -> Unit) {
        val failure = assertFailsWith<BusinessCallException> { call() }
        assertEquals(code, assertIs<BusinessCallFailure.Reported>(failure.failure).error.code)
    }

    suspend inline fun assertUnconfirmed(call: () -> Unit) {
        val failure = assertFailsWith<BusinessCallException> { call() }
        assertIs<BusinessCallFailure.Unconfirmed>(failure.failure)
    }
}

private class ControlledOpenAiLogin : OpenAiLoginClient {
    val exchangeCalls = AtomicInteger(0)
    val pollCalls = AtomicInteger(0)
    private val userCodeCounter = AtomicInteger(0)
    @Volatile var exchangeEntered = CompletableDeferred<Unit>()
    @Volatile var exchangeGate: CompletableDeferred<Unit>? = null
    @Volatile var ignoreCancellationAndCleanupGate: CompletableDeferred<Unit>? = null
    @Volatile var pollEntered = CompletableDeferred<Unit>()
    @Volatile var pollCancelled = CompletableDeferred<Unit>()
    @Volatile private var pollQueue = Channel<OpenAiLoginResult<OpenAiDeviceCodePoll>>(Channel.UNLIMITED)

    fun reset() {
        exchangeEntered = CompletableDeferred()
        exchangeGate = null
        ignoreCancellationAndCleanupGate = null
        pollEntered = CompletableDeferred()
        pollCancelled = CompletableDeferred()
        pollQueue = Channel(Channel.UNLIMITED)
    }

    fun sendNextPoll(result: OpenAiLoginResult<OpenAiDeviceCodePoll>) {
        pollQueue.trySend(result)
    }

    override fun authorizationUrl(request: OpenAiLoginAuthorization): String =
        error("OpenAI uses Device Code Flow.")

    override suspend fun requestDeviceCode(): OpenAiLoginResult<OpenAiDeviceCodeChallenge> =
        OpenAiResult.Success(
            OpenAiDeviceCodeChallenge(
                deviceAuthId = "secret-device-auth-id",
                userCode = "DEV-${userCodeCounter.incrementAndGet()}",
                verificationUrl = "https://auth.openai.com/codex/device",
                callbackRedirectUri = "https://auth.openai.com/deviceauth/callback",
                intervalSeconds = 1L,
            ),
        )

    override suspend fun pollDeviceCodeAuthorization(
        challenge: OpenAiDeviceCodeChallenge,
    ): OpenAiLoginResult<OpenAiDeviceCodePoll> {
        pollCalls.incrementAndGet()
        pollEntered.complete(Unit)
        try {
            return pollQueue.receive()
        } catch (cancelled: CancellationException) {
            pollCancelled.complete(Unit)
            throw cancelled
        }
    }

    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> {
        exchangeCalls.incrementAndGet()
        exchangeEntered.complete(Unit)
        val gate = exchangeGate
        val cleanup = ignoreCancellationAndCleanupGate
        if (cleanup != null) {
            withContext(NonCancellable) {
                gate?.await()
                cleanup.await()
            }
        } else {
            gate?.await()
        }
        val payload = Base64.UrlSafe.encode("""{"email":"secret@example.com","https://api.openai.com/auth":{"chatgpt_account_id":"secret-account-id","chatgpt_plan_type":"plus"}}""".encodeToByteArray()).trimEnd('=')
        return OpenAiResult.Success(
            OpenAiSubscriptionTokens(
                idToken = "e30.$payload.secret-id-token",
                accessToken = "secret-access-token",
                refreshToken = "secret-refresh-token",
                accountId = "secret-account-id",
            ),
        )
    }

    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = error("Not used in OAuthDomainTest")
}

private class MutableClock(initial: Instant) : Clock {
    private val current = AtomicReference(initial)
    override fun now(): Instant = current.get()
    fun advanceBy(duration: Duration) {
        current.updateAndGet { it + duration }
    }
}

private class DeadlineGate {
    private val channels = OAuthDeadlineStage.entries.associateWith { Channel<CompletableDeferred<Unit>>(Channel.UNLIMITED) }
    suspend fun await(stage: OAuthDeadlineStage, duration: Duration) {
        val gate = CompletableDeferred<Unit>()
        channels.getValue(stage).send(gate)
        try {
            gate.await()
        } finally {
            gate.cancel()
        }
    }
    suspend fun take(stage: OAuthDeadlineStage): CompletableDeferred<Unit> {
        val channel = channels.getValue(stage)
        while (true) {
            val gate = channel.receive()
            if (!gate.isCancelled) return gate
        }
    }
}

private class MockMcpOAuthServer(val origin: String)

private suspend fun withMockMcpOAuthServer(block: suspend (MockMcpOAuthServer) -> Unit) {
    val server = embeddedServer(Jetty, configure = { configureCloudJetty(); connector { host = "127.0.0.1"; port = 0 } }) {
        routing {
            post("/token") {
                call.respondText(
                    """{"access_token":"mcp-access","refresh_token":"mcp-refresh","token_type":"Bearer","expires_in":3600}""",
                    ContentType.Application.Json,
                )
            }
        }
    }
    server.startSuspend(wait = false)
    val port = server.engine.resolvedConnectors().single().port
    try {
        block(MockMcpOAuthServer("http://127.0.0.1:$port"))
    } finally {
        withContext(NonCancellable) {
            server.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000)
        }
    }
}
