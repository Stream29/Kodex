package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.Span
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessJsonContentType
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessWireException
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

class BusinessErrorDiagnosticsTest {
    private val route = GlobalBusinessRoutes.validateDirectory
    private val agent = BusinessParameters.Agent(AgentId(37))
    private val directory = DirectoryQuery(".", ".", "fixture")
    private val secret = "fixture-credential-never-render"
    private val details = buildJsonObject { put("message", "remote file system is read-only") }

    @Test
    fun wireDiagnosticsUseSchemaPathsAndSyntaxOffsetsWithoutInput() {
        val typed = assertFailsWith<BusinessWireException> {
            BusinessJson.decode(BusinessError.serializer(), """{"code":"INVALID_REQUEST","requestId":["$secret"]}""")
        }
        assertEquals("\"field_validation\"", typed.details["category"].toString())
        assertEquals("\"$.requestId\"", typed.details["field"].toString())
        assertEquals("\"kotlin.String\"", typed.details["expected"].toString())
        assertNull(typed.cause)
        assertFalse(secret in typed.toString())

        val syntax = assertFailsWith<BusinessWireException> {
            BusinessJson.decode(BusinessError.serializer(), """{"$secret":1,"$secret":2}""")
        }
        assertEquals("\"duplicate_member\"", syntax.details["category"].toString())
        assertEquals((secret.length + 6).toString(), syntax.details["offset"].toString())
        assertFalse(secret in syntax.details.toString())
    }

    @Test
    fun httpUsesValidatedDetailsAndDoesNotEchoMalformedBodiesOrCorrelationIds() = runTest {
        val valid = transport { request ->
            val error = BusinessError(BusinessErrorCode.INTERNAL, request.requestId, BusinessEffect.Unknown, details)
            reply(request, BusinessJson.encode(BusinessError.serializer(), error), status = 500)
        }
        val reported = assertFailsWith<BusinessCallException> {
            businessHttpClient(TestBusinessProtocolVersion, valid).unary(route, Unit, directory)
        }
        assertEquals(details, assertIs<BusinessCallFailure.Reported>(reported.failure).error.details)
        assertContains(reported.message.orEmpty(), "remote file system is read-only")

        val malformed = transport { request ->
            reply(request, """{"code":"$secret","requestId":}""", status = 500)
        }
        val invalid = assertFailsWith<BusinessCallException> {
            businessHttpClient(TestBusinessProtocolVersion, malformed).unary(route, Unit, directory)
        }
        assertEquals(BusinessCallFailure.Unconfirmed, invalid.failure)
        assertIs<BusinessWireException>(invalid.cause)
        assertContains(invalid.message.orEmpty(), "UTF-16 offset")
        assertFalse(secret in invalid.message.orEmpty())

        val wrongId = transport { request ->
            val error = BusinessError(BusinessErrorCode.INTERNAL, secret, details = buildJsonObject { put("message", secret) })
            reply(request, BusinessJson.encode(BusinessError.serializer(), error), status = 500)
        }
        val unmatched = assertFailsWith<BusinessCallException> {
            businessHttpClient(TestBusinessProtocolVersion, wrongId).unary(route, Unit, directory)
        }
        assertNull(unmatched.reportedError)
        assertContains(unmatched.message.orEmpty(), "error request ID did not match this request")
        assertFalse(secret in unmatched.message.orEmpty())

        val proxy = transport { request ->
            reply(request, "Authorization: Bearer $secret", status = 502, type = "text/html; extension=$secret")
        }
        val proxyFailure = assertFailsWith<BusinessCallException> {
            businessHttpClient(TestBusinessProtocolVersion, proxy).unary(route, Unit, directory, mayRetry = { false })
        }
        assertContains(proxyFailure.message.orEmpty(), "Unexpected HTTP 502 (text/html)")
        assertFalse(secret in proxyFailure.message.orEmpty())
    }

    @Test
    fun malformedSseFrameRetainsRequestContextWithoutEchoingTheFrame() = runTest {
        val stream = StatelessAgentRoutes.headChanges
        lateinit var attempted: BusinessHttpRequest
        val direct = transport { request ->
            attempted = request
            reply(request, "event: snapshot\ndata: {\"$secret\":}\n\n", type = BusinessSseContentType)
        }
        val failure = assertFailsWith<BusinessCallException> {
            businessHttpClient(TestBusinessProtocolVersion, direct).snapshots(stream, agent, Unit).first()
        }
        val message = failure.message.orEmpty()
        assertEquals(BusinessCallFailure.Unconfirmed, failure.failure)
        assertIs<BusinessWireException>(failure.cause)
        assertContains(message, "SSE frame (HTTP 200)")
        assertContains(message, "[${stream.id}]")
        assertContains(message, "${attempted.method} ${attempted.target}")
        assertContains(message, "requestId=${attempted.requestId}")
        assertFalse(secret in message)
    }

    @Test
    fun sseSurfacesTheValidatedTerminalDetails() = runTest {
        val stream = StatelessAgentRoutes.headChanges
        val plain = transport { request ->
            val error = BusinessError(BusinessErrorCode.INTERNAL, request.requestId, details = details)
            reply(request, BusinessSse.frame(BusinessSseEvent.Error, BusinessError.serializer(), error), type = BusinessSseContentType)
        }
        val ordinary = assertFailsWith<BusinessCallException> {
            businessHttpClient(TestBusinessProtocolVersion, plain).snapshots(stream, agent, Unit).first()
        }
        assertEquals(details, ordinary.reportedError?.details)
        assertContains(ordinary.message.orEmpty(), "SSE terminal error (HTTP 200)")

        assertContains(ordinary.message.orEmpty(), "[${stream.id}]")
    }

    @Test
    fun historyPreservesTheReportedClockMismatchAndRequestContext() = runTest {
        lateinit var error: BusinessError
        val history = transport { request ->
            assertEquals("/api/agents/37/history", request.target)
            error = BusinessError(BusinessErrorCode.REVERT_CLOCK_MISMATCH, request.requestId, BusinessEffect.NotApplied, details)
            reply(request, BusinessJson.encode(BusinessError.serializer(), error), status = 409)
        }
        val client = httpAgentBusiness(businessHttpClient(TestBusinessProtocolVersion, history))
        val failure = assertFailsWith<BusinessCallException> {
            client.history(agent.agentId, AgentHistoryQuery.IndexPage(TimelineHead(RevertClock(2), 7), Span(1, 7), 1))
        }
        val reported = assertIs<BusinessCallFailure.Reported>(failure.failure)
        assertEquals(error, reported.error)
        assertSame(reported.error, failure.reportedError)
        assertContains(failure.message.orEmpty(), "[A68]")
    }

    private fun transport(respond: (BusinessHttpRequest) -> BusinessHttpReply): BusinessHttpTransport =
        object : BusinessHttpTransport {
            override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply = respond(request)
        }

    private fun reply(
        request: BusinessHttpRequest, text: String, status: Int = 200, type: String = BusinessJsonContentType,
    ): BusinessHttpReply = object : BusinessHttpReply {
        override val status = status
        override val contentType = type
        override val requestId = request.requestId
        private val bytes = text.encodeToByteArray()
        private var position = 0

        override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
            if (position == bytes.size) return -1
            val count = minOf(length, bytes.size - position)
            bytes.copyInto(destination, offset, position, position + count)
            position += count
            return count
        }

        override fun close() = Unit
    }
}
