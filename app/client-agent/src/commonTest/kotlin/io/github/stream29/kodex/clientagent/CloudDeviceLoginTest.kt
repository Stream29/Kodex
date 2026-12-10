package io.github.stream29.kodex.clientagent

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private const val Backend = "https://backend.test/prefix"
private const val DisplayCode = "BD4H-567Q"
private val PollCode = "p".repeat(43)
private val IssuedToken = "kdx_" + "t".repeat(43)
private val FrontendTarget = CloudDeviceLoginTarget(CloudDeviceLoginRole.Frontend, "workstation")
private val AgentTarget = CloudDeviceLoginTarget(CloudDeviceLoginRole.Agent, "runner", "env-1")

val cloudDeviceLoginTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("displays only the user code and polls the original backend after pending and slow_down") {
        var polls = 0
        val delays = mutableListOf<Duration>()
        HttpClient(MockEngine { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("backend.test", request.url.host)
            assertEquals("", request.url.parameters.names().joinToString())
            assertEquals(null, request.headers[HttpHeaders.Authorization])
            val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
            when (request.url.encodedPath) {
                "/prefix/api/v1/auth/device/start" -> {
                    assertEquals("frontend", body["role"]?.jsonPrimitive?.content)
                    assertEquals("workstation", body["label"]?.jsonPrimitive?.content)
                    respond(startReply("$Backend/auth/device?user_code=$DisplayCode"))
                }
                "/prefix/api/v1/auth/device/poll" -> {
                    assertEquals(PollCode, body["device_code"]?.jsonPrimitive?.content)
                    when (++polls) {
                        1 -> respond("""{"error":"pending"}""", HttpStatusCode.BadRequest)
                        2 -> respond("""{"error":"slow_down"}""", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "2"))
                        else -> respond(issueReply("FrontendClient"))
                    }
                }
                else -> error("Unexpected login URL.")
            }
        }).use { client ->
            val transport = CloudDeviceLoginTransport(Backend, client) { delays += it }
            val challenge = transport.start(FrontendTarget)
            assertEquals(DisplayCode, challenge.userCode)
            assertEquals("$Backend/auth/device?user_code=$DisplayCode", challenge.verificationUri)
            assertFalse(challenge.toString().contains(PollCode))
            assertEquals(IssuedToken, transport.awaitApproval(challenge))
            assertEquals(3, polls)
            assertEquals(listOf(1.seconds, 1.seconds, 6.seconds), delays)
        }
    }

    test("rejects approval URL on another host and redirects for password sign-in") {
        HttpClient(MockEngine {
            respond(startReply("https://other.test/auth/device?user_code=$DisplayCode"))
        }).use { client ->
            val transport = CloudDeviceLoginTransport(Backend, client)
            val failure = assertFailsWith<IllegalStateException> { transport.start(FrontendTarget) }
            assertTrue(failure.message.orEmpty().contains("does not match this backend"))
            assertFalse(failure.message.orEmpty().contains(PollCode))
        }

        HttpClient(MockEngine {
            respond("", HttpStatusCode.TemporaryRedirect, headersOf(HttpHeaders.Location, "https://other.test/"))
        }) { followRedirects = false }.use { client ->
            val failure = assertFailsWith<IllegalStateException> {
                CloudDeviceLoginTransport(Backend, client).password("admin", "fixture password", FrontendTarget)
            }
            assertTrue(failure.message.orEmpty().contains("307"))
            assertFalse(failure.message.orEmpty().contains("fixture password"))
        }
    }

    test("password issuance demands HTTPS remotely and checks the exact requested daemon environment") {
        assertFailsWith<IllegalArgumentException> {
            loginCloudDeviceWithPassword("http://backend.test", "admin", "fixture password", AgentTarget)
        }
        var attempts = 0
        HttpClient(MockEngine { request ->
            assertEquals("/prefix/api/v1/auth/cli/login/password", request.url.encodedPath)
            val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
            assertEquals("admin", body["username"]?.jsonPrimitive?.content)
            assertEquals("fixture password", body["password"]?.jsonPrimitive?.content)
            assertEquals("agent", body["role"]?.jsonPrimitive?.content)
            assertEquals("env-1", body["environment_id"]?.jsonPrimitive?.content)
            val environment = if (++attempts == 1) "env-1" else "not-this-environment"
            respond(issueReply("EnvironmentAgent", environment), HttpStatusCode.Created)
        }).use { client ->
            val transport = CloudDeviceLoginTransport(Backend, client)
            assertEquals(IssuedToken, transport.password("admin", "fixture password", AgentTarget))
            val failure = assertFailsWith<IllegalStateException> { transport.password("admin", "fixture password", AgentTarget) }
            assertTrue(failure.message.orEmpty().contains("does not match the requested device"))
            assertFalse(failure.message.orEmpty().contains(IssuedToken))
        }
    }

    test("reports network cause chains without echoing the password or serialized body") {
        val password = "fixture password"
        HttpClient(MockEngine {
            throw IllegalStateException(
                "TLS handshake failed for backend.test\n{\"password\":\"$password\"}",
                IllegalArgumentException("certificate has expired"),
            )
        }).use { client ->
            val failure = assertFailsWith<IllegalStateException> {
                CloudDeviceLoginTransport(Backend, client).password("admin", password, FrontendTarget)
            }
            val diagnostic = failure.stackTraceToString()
            assertTrue("cli/login/password" in diagnostic)
            assertTrue("TLS handshake failed for backend.test" in diagnostic)
            assertTrue("certificate has expired" in diagnostic)
            assertFalse(password in diagnostic)
            assertFalse("{\"password\"" in diagnostic)
        }
    }

    test("reports structured HTTP and parse errors but never a response credential") {
        var attempt = 0
        HttpClient(MockEngine {
            if (++attempt == 1) {
                respond(
                    """{"error":"service_unavailable","error_description":"credential store is offline (token=$IssuedToken)","token":"$IssuedToken"}""",
                    HttpStatusCode.ServiceUnavailable,
                )
            } else {
                respond("""{"token":"$IssuedToken","record":{}}""", HttpStatusCode.Created)
            }
        }).use { client ->
            val transport = CloudDeviceLoginTransport(Backend, client)
            val rejected = assertFailsWith<IllegalStateException> { transport.password("admin", "fixture", FrontendTarget) }
            assertTrue("HTTP 503" in rejected.message.orEmpty())
            assertTrue("credential store is offline" in rejected.message.orEmpty())
            assertFalse(IssuedToken in rejected.stackTraceToString())

            val malformed = assertFailsWith<IllegalStateException> { transport.password("admin", "fixture", FrontendTarget) }
            assertTrue("HTTP 201" in malformed.message.orEmpty())
            assertTrue("role" in malformed.message.orEmpty())
            assertFalse(IssuedToken in malformed.stackTraceToString())
        }
    }
}

private fun startReply(uri: String): String =
    """{"verification_uri":"$uri","user_code":"$DisplayCode","device_code":"$PollCode","interval_seconds":1}"""

private fun issueReply(role: String, environment: String? = null): String =
    """{"token":"$IssuedToken","record":{"role":"$role","bound_environment_id":${environment?.let { "\"$it\"" } ?: "null"}}}"""
