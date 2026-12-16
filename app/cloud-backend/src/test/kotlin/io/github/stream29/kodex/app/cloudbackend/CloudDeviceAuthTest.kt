package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val DeviceTestOrigin = "https://kodex.test"
private const val ApprovalPath = "/auth/device"
private const val StartPath = "/api/v1/auth/device/start"
private const val PollPath = "/api/v1/auth/device/poll"

val deviceAuthUnitTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("canonicalize only valid user codes and reject inconsistent role bindings") {
        assertEquals("ABCD-2345", canonicalDeviceUserCode(" abcd2345 "))
        assertEquals("ABCD-2345", canonicalDeviceUserCode("abcd-2345"))
        assertNull(canonicalDeviceUserCode("<script>"))
        assertNull(DeviceTokenTarget.parse("frontend", "Laptop", "node"))
        assertNull(DeviceTokenTarget.parse("agent", "Laptop", null))
    }
}

private suspend fun PostgresDatabase.advanceDeviceTime(seconds: Int) {
    suspendTransaction {
        exec(
            """UPDATE cloud_device_auth SET next_poll_at = next_poll_at - interval '$seconds seconds',
               expires_at = expires_at - interval '$seconds seconds'""",
        )
    }
}

val cloudDeviceAuthTest by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    test("two replicas share polling cadence and atomically issue only one token with its original binding") {
        val pool = adminPool()
        withIsolatedAuthDatabase(pool) { db ->
            openBoundedReadOnlyCopy(db, pool.postgres.credentials).use { peer ->
                val tokens = PostgresDeviceTokenStore(db)
                val a = CloudDeviceAuth(db, tokens)
                val b = CloudDeviceAuth(peer, PostgresDeviceTokenStore(peer))
                for (target in listOf(
                    assertNotNull(DeviceTokenTarget.parse("frontend", "Laptop", null)),
                    assertNotNull(DeviceTokenTarget.parse("agent", "Workstation", "node")),
                )) {
                    val started = assertNotNull(a.start(target, "source"))
                    assertEquals(5, started.intervalSeconds)
                    assertEquals(43, started.deviceCode.length)
                    assertNotEquals(started.deviceCode, started.userCode)
                    assertEquals(target, b.pendingTarget(started.userCode))
                    assertEquals(CloudDeviceAuth.Poll.Expired, b.poll(started.userCode))
                    assertEquals(CloudDeviceAuth.Poll.SlowDown(10), b.poll(started.deviceCode))
                    db.advanceDeviceTime(10)
                    assertEquals(CloudDeviceAuth.Poll.Pending, a.poll(started.deviceCode))
                    assertTrue(b.decide(started.userCode, approved = true))
                    assertFalse(a.decide(started.userCode, approved = false))
                    assertEquals(CloudDeviceAuth.Poll.SlowDown(15), b.poll(started.deviceCode))
                    db.advanceDeviceTime(15)
                    val results = coroutineScope {
                        listOf(a, b).map { async { it.poll(started.deviceCode) } }.awaitAll()
                    }
                    val issued = results.filterIsInstance<CloudDeviceAuth.Poll.Claimed>().single().issued
                    assertEquals(1, results.count { it == CloudDeviceAuth.Poll.Expired })
                    val stored = assertNotNull(tokens.verifyDeviceToken(issued.plaintextToken))
                    assertEquals(target.label, stored.label)
                    assertEquals(target.role, stored.role)
                    assertEquals(target.environmentId, stored.boundEnvironmentId)
                    assertEquals(1, tokens.listTokens().count { it.label == target.label })
                }
            }
        }
    }

    test("a failed token write rolls the claim back") {
        withIsolatedAuthDatabase(adminPool()) { db ->
            val tokens = PostgresDeviceTokenStore(db)
            val auth = CloudDeviceAuth(db, tokens)
            val started = assertNotNull(auth.start(DeviceTokenTarget(TokenRole.FrontendClient, "", null), "source"))
            assertTrue(auth.decide(started.userCode, approved = true))
            db.advanceDeviceTime(5)
            assertFailsWith<IllegalArgumentException> { auth.poll(started.deviceCode) }
            assertFailsWith<IllegalArgumentException> { auth.poll(started.deviceCode) }
            assertTrue(tokens.listTokens().isEmpty())
        }
    }

    test("share admission limits across replicas, expire abandoned approvals and consume denials once") {
        val pool = adminPool()
        withIsolatedAuthDatabase(pool) { db ->
            openBoundedReadOnlyCopy(db, pool.postgres.credentials).use { peer ->
                val a = CloudDeviceAuth(db, PostgresDeviceTokenStore(db), maxActive = 2, maxActivePerSource = 1)
                val b = CloudDeviceAuth(peer, PostgresDeviceTokenStore(peer), maxActive = 2, maxActivePerSource = 1)
                val target = assertNotNull(DeviceTokenTarget.parse("frontend", "Laptop", null))
                val abandoned = coroutineScope {
                    listOf(a, b).map { async { it.start(target, "one") } }.awaitAll().filterNotNull().single()
                }
                assertTrue(b.decide(abandoned.userCode, approved = true))
                assertNull(a.start(target, "one"))
                val denied = assertNotNull(a.start(target, "two"))
                assertNull(b.start(target, "three"))
                assertTrue(b.decide(denied.userCode, approved = false))
                assertFalse(a.decide(denied.userCode, approved = true))
                db.advanceDeviceTime(5)
                assertEquals(CloudDeviceAuth.Poll.Denied, a.poll(denied.deviceCode))
                assertEquals(CloudDeviceAuth.Poll.Expired, b.poll(denied.deviceCode))
                db.advanceDeviceTime(295)
                assertEquals(CloudDeviceAuth.Poll.Expired, b.poll(abandoned.deviceCode))
                assertNotNull(a.start(target, "one"))
            }
        }
    }

    test("authorize from a browser session, enforce role and Origin, and persist only a claimed scoped token") {
        withIsolatedCloudStorage(adminPool(), prefix = "device_auth") { lease ->
            withContext(Dispatchers.IO) {
            val database = lease.database
            val config = lease.namespaces.serverConfig(publicBaseUrl = DeviceTestOrigin, insecureHttp = true)
            val proxies = TrustedProxyAllowlist(emptyList())
            val tokens = PostgresDeviceTokenStore(database)
            val registry = lease.agentCliRegistry("device")
            val auth = CloudDeviceAuth(database, tokens)
            val session = database.transaction { tokens.insertBrowserSession(this, null, BrowserAuthMethod.Password, 3600) }
            val environmentBearer = tokens.createToken("Existing daemon", TokenRole.EnvironmentAgent, EnvironmentId("existing"))
            val agentCli = registry.issue(
                AgentCliHostKey(AgentId(1), "test-device-flow", EnvironmentId("existing"), ConnectionGeneration(1)),
            )

            testApplication {
                application {
                    installCloudJsonAndStatusPages()
                    installCloudSecurityAndAuthPlugins(config, proxies, database, tokens, registry)
                    routing {
                        route("/api/v1") { installCloudDeviceAuthApi(config, proxies, database, tokens, registry, auth) }
                        installCloudDeviceApproval(config, proxies, database, tokens, registry, auth)
                        installCloudStaticWebRoutes(config)
                    }
                }
                val browser = createClient { followRedirects = false }
                val label = "<img src=x onerror=oops> & \"' Desktop"
                val environment = "<online> & node"
                val startBody = """{"role":"agent","label":"<img src=x onerror=oops> & \"' Desktop","environment_id":"$environment"}"""

                suspend fun sendJson(path: String, body: String, bearer: String? = null, origin: String? = null) =
                    browser.post(path) {
                        contentType(ContentType.Application.Json)
                        if (bearer != null) header(HttpHeaders.Authorization, "Bearer $bearer")
                        if (origin != null) header(HttpHeaders.Origin, origin)
                        setBody(body)
                    }

                suspend fun start(body: String = startBody): StartDeviceAuthResponse {
                    val response = sendJson(StartPath, body)
                    assertEquals(HttpStatusCode.OK, response.status)
                    assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
                    return WireJson.decodeFromString(response.bodyAsText())
                }

                suspend fun approvalPage(code: String, cookie: Boolean, bearer: String? = null) =
                    browser.get("$ApprovalPath?user_code=$code") {
                        if (cookie) header(HttpHeaders.Cookie, "$CloudSessionCookieName=$session")
                        if (bearer != null) header(HttpHeaders.Authorization, "Bearer $bearer")
                    }

                suspend fun decide(
                    code: String,
                    confirmation: String = code,
                    decision: String = "approve",
                    origin: String? = DeviceTestOrigin,
                    cookie: Boolean = true,
                    bearer: String? = null,
                    extraOrigin: String? = null,
                ) = browser.post(ApprovalPath) {
                    contentType(ContentType.Application.FormUrlEncoded)
                    if (origin != null) header(HttpHeaders.Origin, origin)
                    if (extraOrigin != null) header(HttpHeaders.Origin, extraOrigin)
                    if (cookie) header(HttpHeaders.Cookie, "$CloudSessionCookieName=$session")
                    if (bearer != null) header(HttpHeaders.Authorization, "Bearer $bearer")
                    setBody("user_code=$code&confirmation_code=$confirmation&decision=$decision")
                }

                assertEquals(HttpStatusCode.BadRequest, sendJson(StartPath, """{"role":"agent","label":"No environment"}""").status)
                assertEquals(HttpStatusCode.BadRequest, sendJson(StartPath, """{"role":"frontend","label":"No binding","environment_id":"node"}""").status)
                assertEquals(HttpStatusCode.BadRequest, sendJson(StartPath, """{"role":"AgentCli","label":"Wrong role"}""").status)
                assertEquals(HttpStatusCode.Forbidden, sendJson(StartPath, startBody, origin = "https://other.test").status)

                val started = start()
                val pollBody = """{"device_code":"${started.deviceCode}"}"""
                assertEquals("$DeviceTestOrigin$ApprovalPath?user_code=${started.userCode}", started.verificationUri)
                assertFalse(started.verificationUri.contains(started.deviceCode))
                for (bearer in listOf(agentCli.plaintextToken, environmentBearer.plaintextToken)) {
                    assertEquals(HttpStatusCode.Forbidden, sendJson(StartPath, startBody, bearer).status)
                    assertEquals(HttpStatusCode.Forbidden, sendJson(PollPath, pollBody, bearer).status)
                    assertEquals(HttpStatusCode.Forbidden, approvalPage(started.userCode, cookie = true, bearer = bearer).status)
                    assertEquals(HttpStatusCode.Forbidden, decide(started.userCode, bearer = bearer).status)
                }
                assertEquals(HttpStatusCode.Unauthorized, decide(started.userCode, bearer = "invalid").status)

                val redirect = approvalPage(started.userCode, cookie = false)
                assertEquals(HttpStatusCode.Found, redirect.status)
                assertEquals("no-store", redirect.headers[HttpHeaders.CacheControl])
                assertEquals("/?device=${started.userCode}", redirect.headers[HttpHeaders.Location])
                assertEquals("strict-origin", redirect.headers["Referrer-Policy"])
                assertFalse(redirect.bodyAsText().contains(label))
                assertEquals(HttpStatusCode.Unauthorized, decide(started.userCode, cookie = false).status)
                assertEquals(HttpStatusCode.Forbidden, decide(started.userCode, origin = null).status)
                assertEquals(HttpStatusCode.Forbidden, decide(started.userCode, origin = "null").status)
                assertEquals(HttpStatusCode.Forbidden, decide(started.userCode, origin = "https://other.test").status)
                assertEquals(HttpStatusCode.Forbidden, decide(started.userCode, extraOrigin = DeviceTestOrigin).status)

                val page = approvalPage(started.userCode, cookie = true)
                assertEquals(HttpStatusCode.OK, page.status)
                assertEquals("no-store", page.headers[HttpHeaders.CacheControl])
                assertContains(assertNotNull(page.headers["Content-Security-Policy"]), "frame-ancestors 'none'")
                val html = page.bodyAsText()
                assertContains(html, "&lt;img src=x onerror=oops&gt; &amp; &quot;&#39; Desktop")
                assertContains(html, "&lt;online&gt; &amp; node")
                assertContains(html, "<dd>agent</dd>")
                assertContains(html, """<input name="confirmation_code" required""")
                assertFalse(html.contains(started.deviceCode))
                assertFalse(html.contains("<img"))
                assertEquals(HttpStatusCode.BadRequest, decide(started.userCode, confirmation = "").status)
                val wrongCode = (if (started.userCode.startsWith('A')) "B" else "A") + started.userCode.drop(1)
                assertEquals(HttpStatusCode.BadRequest, decide(started.userCode, confirmation = wrongCode).status)

                val slow = sendJson(PollPath, pollBody)
                slow.assertDevicePollError(HttpStatusCode.TooManyRequests, "slow_down")
                assertEquals("10", slow.headers[HttpHeaders.RetryAfter])
                database.advanceDeviceTime(10)
                sendJson(PollPath, pollBody).assertDevicePollError(HttpStatusCode.BadRequest, "pending")
                val approval = decide(started.userCode, confirmation = started.userCode.lowercase().replace("-", ""))
                assertEquals(HttpStatusCode.OK, approval.status)
                assertEquals("no-store", approval.headers[HttpHeaders.CacheControl])
                val approvalHtml = approval.bodyAsText()
                assertContains(approvalHtml, "Device approved.")
                assertFalse(approvalHtml.contains(started.deviceCode))
                assertEquals(HttpStatusCode.Gone, decide(started.userCode).status)
                assertEquals(1, tokens.listTokens().size) // Only the pre-existing daemon token.

                database.advanceDeviceTime(10)
                val result = sendJson(PollPath, pollBody)
                assertEquals(HttpStatusCode.OK, result.status)
                assertEquals("no-store", result.headers[HttpHeaders.CacheControl])
                val issued = WireJson.decodeFromString<IssuedDeviceToken>(result.bodyAsText())
                assertEquals(label, issued.record.label)
                assertEquals(TokenRole.EnvironmentAgent, issued.record.role)
                assertEquals(EnvironmentId(environment), issued.record.boundEnvironmentId)
                assertEquals(issued.record.tokenId, tokens.verifyDeviceToken(issued.plaintextToken)?.tokenId)
                assertFalse(approvalHtml.contains(issued.plaintextToken))
                sendJson(PollPath, pollBody).assertDevicePollError(HttpStatusCode.BadRequest, "expired")

                val denied = start("""{"role":"frontend","label":"Denied frontend"}""")
                val abandoned = start("""{"role":"frontend","label":"Abandoned frontend"}""")
                val frontend = start("""{"role":"frontend","label":"Approved frontend"}""")
                val frontendHtml = approvalPage(frontend.userCode, cookie = true).bodyAsText()
                assertContains(frontendHtml, "<dd>frontend</dd>")
                assertContains(frontendHtml, "<dd><bdi>None</bdi></dd>")
                assertEquals(HttpStatusCode.OK, decide(denied.userCode, decision = "deny").status)
                assertEquals(HttpStatusCode.OK, decide(abandoned.userCode).status)
                assertEquals(HttpStatusCode.OK, decide(frontend.userCode).status)
                database.advanceDeviceTime(5)
                sendJson(PollPath, """{"device_code":"${denied.deviceCode}"}""")
                    .assertDevicePollError(HttpStatusCode.BadRequest, "denied")
                val frontendResult = sendJson(PollPath, """{"device_code":"${frontend.deviceCode}"}""")
                assertEquals(HttpStatusCode.OK, frontendResult.status)
                val issuedFrontend = WireJson.decodeFromString<IssuedDeviceToken>(frontendResult.bodyAsText())
                assertEquals(TokenRole.FrontendClient, issuedFrontend.record.role)
                assertNull(issuedFrontend.record.boundEnvironmentId)
                database.advanceDeviceTime(295)
                sendJson(PollPath, """{"device_code":"${abandoned.deviceCode}"}""")
                    .assertDevicePollError(HttpStatusCode.BadRequest, "expired")
                assertEquals(3, tokens.listTokens().size)
            }
            }
        }
    }
}

private suspend fun HttpResponse.assertDevicePollError(expectedStatus: HttpStatusCode, error: String) {
    assertEquals(expectedStatus, status)
    assertEquals("no-store", headers[HttpHeaders.CacheControl])
    assertEquals(CloudErrorResponse(error), WireJson.decodeFromString(bodyAsText()))
}
