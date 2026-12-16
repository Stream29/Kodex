package io.github.stream29.kodex.rpc.client.http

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
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.OAuthAttemptFailureReason
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HttpGlobalOAuthTest {
    private val ref = AttemptRef("AAAAAAAAAAAAAAAAAAAAAA")
    private val target = OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew())

    @Test
    fun startReleaseAndCancelSendCommandNoncesAndNeverReplayOnFailure() = runTest {
        val started = OAuthAttemptStarted(ref, OAuthChallenge.DeviceCode("https://auth.openai.com/codex/device", "ABCD-1234"))
        val script = Script { n, req ->
            when (n) {
                0 -> {
                    assertEquals(BusinessHttpMethod.POST, req.method)
                    assertEquals("/api/oauth/attempts", req.target)
                    assertNotNull(req.commandNonce)
                    reply(req, GlobalBusinessRoutes.startOAuthAttempt.encodeValue(started))
                }
                1 -> {
                    assertEquals(BusinessHttpMethod.POST, req.method)
                    assertEquals("/api/oauth/attempts/${ref.value}/release-pending", req.target)
                    assertNotNull(req.commandNonce)
                    assertNull(req.body)
                    reply(req, "", status = 204)
                }
                else -> {
                    assertEquals(BusinessHttpMethod.POST, req.method)
                    assertEquals("/api/oauth/attempts/${ref.value}/cancel", req.target)
                    assertNotNull(req.commandNonce)
                    assertNull(req.body)
                    reply(req, "", status = 204)
                }
            }
        }
        val oauth = httpGlobalBusiness(script.http)
        assertEquals(started, oauth.startOAuthAttempt(target))
        oauth.releasePendingOAuthAttempt(ref)
        oauth.cancelOAuthAttempt(ref)
        assertEquals(3, script.seen.map { it.commandNonce }.toSet().size)

        val unconfirmed = Script { _, _ -> awaitCancellation() }
        assertEquals(
            BusinessCallFailure.Unconfirmed,
            assertFailsWith<BusinessCallException> {
                httpGlobalBusiness(unconfirmed.http).startOAuthAttempt(target)
            }.failure,
        )
        assertEquals(1, unconfirmed.seen.size)

        for (code in listOf(BusinessErrorCode.OAUTH_BUSY, BusinessErrorCode.INVALID_OAUTH_TARGET)) {
            val rejected = Script { _, req -> errorReply(req, code, BusinessEffect.NotApplied) }
            val failure = assertFailsWith<BusinessCallException> {
                httpGlobalBusiness(rejected.http).startOAuthAttempt(target)
            }.failure
            assertEquals(code, assertIs<BusinessCallFailure.Reported>(failure).error.code)
            assertEquals(1, rejected.seen.size)
        }
    }

    @Test
    fun observeOAuthAttemptRetriesTransientAndStopsOn410() = runTest {
        val route = GlobalBusinessRoutes.observeOAuthAttempt
        val transient = Script { n, req ->
            assertEquals(BusinessHttpMethod.GET, req.method)
            assertEquals("/api/oauth/attempts/${ref.value}/changes", req.target)
            assertNull(req.commandNonce)
            if (n == 0) errorReply(req, BusinessErrorCode.UNAVAILABLE)
            else reply(req, BusinessSse.frame(BusinessSseEvent.Snapshot, route.responseSerializer, OAuthAttemptState.Committed),
                contentType = BusinessSseContentType)
        }
        assertEquals(listOf(OAuthAttemptState.Committed), httpGlobalBusiness(transient.http).observeOAuthAttempt(ref).toList())
        assertEquals(2, transient.seen.size)

        val gone = Script { _, req -> errorReply(req, BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE) }
        val failure = assertFailsWith<BusinessCallException> {
            httpGlobalBusiness(gone.http).observeOAuthAttempt(ref).toList()
        }.failure
        assertEquals(BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE, assertIs<BusinessCallFailure.Reported>(failure).error.code)
        assertEquals(1, gone.seen.size)
    }

    @Test
    fun observeOAuthAttemptReconnectsToSameStreamAndStopsOnTerminal() = runTest {
        val route = GlobalBusinessRoutes.observeOAuthAttempt
        val waiting = BusinessSse.frame(BusinessSseEvent.Snapshot, route.responseSerializer, OAuthAttemptState.WaitingForCallback)
        val failed = BusinessSse.frame(
            BusinessSseEvent.Snapshot,
            route.responseSerializer,
            OAuthAttemptState.Failed(OAuthAttemptFailureReason.ExchangeFailed),
        )
        val script = Script { n, req ->
            when (n) {
                0 -> {
                    assertEquals("/api/oauth/attempts/${ref.value}/changes", req.target)
                    reply(req, waiting, contentType = BusinessSseContentType)
                }
                1 -> {
                    assertEquals("/api/oauth/attempts/${ref.value}/changes", req.target)
                    reply(req, BusinessSse.frame(BusinessSseEvent.Snapshot, route.responseSerializer, OAuthAttemptState.Processing),
                        contentType = BusinessSseContentType)
                }
                else -> {
                    assertEquals("/api/oauth/attempts/${ref.value}/changes", req.target)
                    reply(req, failed, contentType = BusinessSseContentType)
                }
            }
        }
        assertEquals(
            listOf(
                OAuthAttemptState.WaitingForCallback,
                OAuthAttemptState.Processing,
                OAuthAttemptState.Failed(OAuthAttemptFailureReason.ExchangeFailed),
            ),
            httpGlobalBusiness(script.http).observeOAuthAttempt(ref).toList(),
        )
        assertEquals(3, script.seen.size)
        assertTrue(script.replies.all { it.closed })
    }

    private class Script(private val open: suspend (Int, BusinessHttpRequest) -> Reply) : BusinessHttpTransport {
        val seen = mutableListOf<BusinessHttpRequest>()
        val replies = mutableListOf<Reply>()
        val http = businessHttpClient(TestBusinessProtocolVersion, this)
        override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
            val attempt = seen.size
            seen.add(request)
            return open(attempt, request).also(replies::add)
        }
    }

    private class Reply(
        override val status: Int,
        override val contentType: String?,
        override val requestId: String?,
        private val bytes: ByteArray,
    ) : BusinessHttpReply {
        private var at = 0
        var closed = false
            private set

        override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
            if (at == bytes.size) return -1
            val count = minOf(length, bytes.size - at)
            bytes.copyInto(destination, offset, at, at + count)
            at += count
            return count
        }

        override fun close() {
            closed = true
        }
    }

    private fun reply(
        req: BusinessHttpRequest,
        text: String,
        status: Int = 200,
        contentType: String = BusinessJsonContentType,
    ) = Reply(status, contentType, req.requestId, text.encodeToByteArray())

    private fun errorReply(request: BusinessHttpRequest, code: BusinessErrorCode, effect: BusinessEffect? = null) = reply(
        request,
        BusinessJson.encode(BusinessError.serializer(), BusinessError(code, request.requestId, effect)),
        code.status,
    )
}
