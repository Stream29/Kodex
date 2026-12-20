package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessRejected
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserUnavailable
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.rpc.client.http.BusinessHttpReply
import io.github.stream29.kodex.rpc.client.http.BusinessHttpRequest
import io.github.stream29.kodex.rpc.client.http.BusinessHttpTransport
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.contract.http.decode
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CoroutineScope
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Instant

val cloudAskAnswerRouteTest by testSuite {
    test("A63 is absent and A58 reports a withdrawn question as unavailable") {
        assertEquals(listOf("A57", "A59", "A60", "A61", "A62"), StatelessAgentRoutes.controls.map { it.id })
        val failure = AskUserUnavailable(AskId(1)).toAgentBusinessFailure(StatelessAgentRoutes.submitAskUserAnswer.domainErrors)
        assertEquals(BusinessErrorCode.ASK_UNAVAILABLE, assertIs<BusinessRejected>(failure).code)
    }

    test("A58 decodes the client path and answer body and returns the answered entry") {
        val route = StatelessAgentRoutes.submitAskUserAnswer
        val agentId = AgentId(3556)
        val body = BusinessRequests.SubmitAnswer(
            RevertClock(2_147_483_648L),
            RequestUserInputResponse(mapOf("name" to RequestUserInputAnswer(listOf("Ada")))),
        )
        val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("name", "Name", "Your name?")))
        val created = Instant.parse("2026-12-18T00:00:00Z")
        val answered = Instant.parse("2026-12-18T00:01:00Z")
        for (askId in listOf(AskId(3), AskId(Long.MAX_VALUE))) {
            val transport = object : BusinessHttpTransport {
                override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
                    assertEquals(BusinessHttpMethod.POST, request.method)
                    assertEquals("/api/agents/3556/asks/$askId/answer", request.target)
                    val segments = request.target.split('/')
                    val parameters = route.url.decode(
                        mapOf("agentId" to listOf(segments[3]), "askId" to listOf(segments[5])), emptyMap(),
                    )
                    val decoded = BusinessJson.decode(
                        assertNotNull(route.requestSerializer), assertNotNull(request.body).encodeToByteArray(),
                    )
                    assertEquals(BusinessParameters.Ask(agentId, askId), parameters)
                    assertEquals(body, decoded)
                    val entry = AskUserEntry(
                        parameters.askId, questions, AskUserAnswer(decoded.response, answered, decoded.expectedEpoch), created,
                    )
                    val input = route.encodeValue(entry).byteInputStream()
                    return object : BusinessHttpReply {
                        override val status = 200
                        override val contentType = "application/json"
                        override val requestId = request.requestId
                        override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int =
                            input.read(destination, offset, length)
                        override fun close() = input.close()
                    }
                }
            }
            val client = httpAgentBusiness(businessHttpClient("test", transport))
            assertEquals(
                AskUserEntry(askId, questions, AskUserAnswer(body.response, answered, body.expectedEpoch), created),
                client.submitAskUserAnswer(agentId, askId, body),
            )
        }
    }

    test("A58 maps an already answered 64-bit AskId to a domain rejection") {
        val route = StatelessAgentRoutes.submitAskUserAnswer
        val failure = AskUserAlreadyAnswered(AskId(Long.MAX_VALUE)).toAgentBusinessFailure(route.domainErrors)
        val rejection = assertIs<BusinessRejected>(failure)
        assertEquals(BusinessErrorCode.ASK_ALREADY_ANSWERED, rejection.code)
        assertEquals(BusinessEffect.NotApplied, rejection.effect)
    }
}
