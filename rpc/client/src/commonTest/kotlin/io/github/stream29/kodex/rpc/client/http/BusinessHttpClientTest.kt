package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestion
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestionAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserSource
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitPage
import io.github.stream29.kodex.acp.contract.AcpCommitRecord
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.*
import io.github.stream29.kodex.rpc.contract.http.AcpBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AwaitEventsResult
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.TextKey
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class BusinessHttpClientTest {
    private val id = BusinessParameters.Agent(AgentId(37))
    private val directory = DirectoryQuery(".", ".", "fixture")
    private val output = BusinessParameters.Output(id.agentId, 9007199254740997L, TextKey("AAAAAAAAAAAAAAAAAAAAAA"), 0u)
    private val stateFrame = BusinessSse.frame(
        BusinessSseEvent.Snapshot, AgentBusinessRoutes.getStateFlow.responseSerializer, AgentStateSnapshot.AssistantMessage,
    )

    @Test fun acpCatalogReadsCurrentNonceAndTextCompletesWithoutReplayingAtEof() = runTest {
        val nonce = BusinessSse.frame(BusinessSseEvent.Snapshot, AcpBusinessRoutes.streamCatalogNonce.responseSerializer, 42L)
        val prefix = BusinessSse.frame(BusinessSseEvent.Snapshot, AcpBusinessRoutes.followText.responseSerializer, "héllo")
        val delta = BusinessSse.frame(BusinessSseEvent.Snapshot, AcpBusinessRoutes.followText.responseSerializer, "!")
        val script = Script { index, request ->
            val (path, text) = when (index) {
                0 -> "/api/acp/catalog/changes" to nonce
                1 -> "/api/acp/text/${output.textKey.value}/follow" to (BusinessSseKeepalive + prefix + delta)
                2 -> "/api/acp/text/${output.textKey.value}/follow" to BusinessSseKeepalive
                else -> error("Finite text flow reconnected after EOF")
            }
            assertEquals(path, request.target)
            reply(request, text, contentType = BusinessSseContentType, split = 1)
        }
        val acp = httpAcpBusiness(script.http)
        assertEquals(42L, acp.streamCatalogNonce().first())
        assertEquals(listOf("héllo", "!"), acp.followText(output.textKey.value).toList())
        assertEquals(emptyList(), acp.followText(output.textKey.value).toList())
        assertTrue(script.replies.all { it.closed })
    }

    @Test fun eventWaitStopsAtOneSnapshotWithoutInternalRetryAndDistinguishesInterruptedStreams() = runTest {
        val route = GlobalBusinessRoutes.awaitEvents
        val body = AwaitEventsRequest(listOf(CliAwaitEventInput.Timeout(5000)))
        val result = AwaitEventsResult(emptyList(), true, Instant.fromEpochSeconds(10))
        val snapshot = BusinessSse.frame(BusinessSseEvent.Snapshot, route.responseSerializer, result)
        val script = Script { n, req ->
            assertEquals("/api/events/await", req.target)
            when (n) {
                0 -> reply(req, BusinessSseKeepalive + snapshot.dropLast(1), contentType = BusinessSseContentType, split = 1)
                1 -> errorReply(req, BusinessErrorCode.ASK_NOT_FOUND)
                2 -> reply(req, BusinessSseKeepalive + snapshot + "unread content", contentType = BusinessSseContentType, split = 1)
                else -> error("Should not reconnect internally")
            }
        }
        assertEquals(BusinessCallFailure.Transient, assertFailsWith<BusinessCallException> {
            script.http.snapshots(route, Unit, body).toList()
        }.failure)
        assertEquals(1, script.seen.size)
        assertEquals(BusinessErrorCode.ASK_NOT_FOUND, assertIs<BusinessCallFailure.Reported>(
            assertFailsWith<BusinessCallException> { script.http.snapshots(route, Unit, body).toList() }.failure,
        ).error.code)
        assertEquals(listOf(result), script.http.snapshots(route, Unit, body).toList())
        assertTrue(script.replies.all { it.closed })
    }

    @Test fun acpAskAndCommitRangeClientUseTypedRoutesAndFiniteWait() = runTest {
        val args = AcpAskUserArgs(listOf(AcpAskUserQuestion("choice", "Choice", "Proceed?")))
        val answer = AcpAskUserAnswer(mapOf("choice" to AcpAskUserQuestionAnswer(listOf("Yes"))))
        val createdAt = Instant.fromEpochMilliseconds(0)
        val entry = AcpAskUserEntry(1, args, source = AcpAskUserSource.KodexAsk, createdAt = createdAt)
        val types = setOf(AcpCommitType.UserMessage)
        val page = AcpCommitPage(listOf(AcpCommitRecord(0, AcpCommitType.UserMessage, createdAt, "{}")))
        val snapshot = BusinessSse.frame(
            BusinessSseEvent.Snapshot, AcpBusinessRoutes.awaitAcpAskUserAnswer.responseSerializer, answer,
        )
        val script = Script { n, request ->
            val prefix = "/api/acp/sessions/7"
            with(AcpBusinessRoutes) {
                when (n) {
                    0 -> {
                        assertEquals("$prefix/asks", request.target)
                        assertTrue(request.nonReplayable)
                        assertEquals(
                            BusinessRequests.CreateAcpAsk(args, waitForAnswer = true),
                            BusinessJson.decode(checkNotNull(createAcpAskUser.requestSerializer), checkNotNull(request.body)),
                        )
                        reply(request, createAcpAskUser.encodeValue(entry))
                    }
                    1, 4 -> {
                        assertEquals("$prefix/asks/1/await", request.target)
                        assertFalse(request.nonReplayable)
                        assertNull(request.body)
                        // Success must close cleanly without waiting for EOF. Empty EOF is not an answer.
                        reply(request, BusinessSseKeepalive + if (n == 1) snapshot else "",
                            contentType = BusinessSseContentType, split = 1, stall = n == 1)
                    }
                    2 -> {
                        assertEquals("$prefix/commits/count", request.target)
                        assertFalse(request.nonReplayable)
                        reply(request, countCommitsIn.encodeValue(1))
                    }
                    3 -> {
                        assertEquals("$prefix/commits/query", request.target)
                        assertEquals(
                            BusinessRequests.QueryAcpCommits(0, 0, types, AcpCommitDirection.Desc, 1),
                            BusinessJson.decode(checkNotNull(queryCommits.requestSerializer), checkNotNull(request.body)),
                        )
                        reply(request, queryCommits.encodeValue(page))
                    }
                    else -> error("Unexpected replay of an ACP operation")
                }
            }
        }
        val acp = httpAcpBusiness(script.http)
        val session = AcpSessionId(7)
        assertEquals(entry, acp.createAcpAskUser(session, args, waitForAnswer = true))
        assertEquals(answer, acp.awaitAcpAskUserAnswer(session, entry.askId))
        assertEquals(1, acp.countCommitsIn(session, 0, 0, types))
        assertEquals(page, acp.queryCommits(session, 0, 0, types, AcpCommitDirection.Desc, 1))
        assertEquals(BusinessCallFailure.Unconfirmed, assertFailsWith<BusinessCallException> {
            acp.awaitAcpAskUserAnswer(session, entry.askId)
        }.failure)
        assertTrue(script.replies.all { it.closed })
    }

    @Test fun oversizeRequestIsNotSentAndAmbiguousCommandIsNotReplayed() = runTest {
        val badBody = Script { _, _ -> error("Must not open transport") }
        val oversized = directory.copy(path = "x".repeat(256 * 1024))
        val notSent = assertFailsWith<BusinessCallException> {
            badBody.http.unary(GlobalBusinessRoutes.validateDirectory, Unit, oversized)
        }
        assertEquals(BusinessCallFailure.NotSent, notSent.failure)
        assertContains(notSent.message.orEmpty(), "[${GlobalBusinessRoutes.validateDirectory.id}]")
        assertContains(notSent.message.orEmpty(), "Request body exceeds")
        assertIs<IllegalArgumentException>(notSent.cause)
        assertTrue(badBody.seen.isEmpty())

        val missing = Script { _, _ -> awaitCancellation() }
        val timeout = assertFailsWith<BusinessCallException> {
            missing.http.unary(AgentBusinessRoutes.submit, id, BusinessRequests.Submit(emptyList()))
        }
        assertEquals(BusinessCallFailure.Unconfirmed, timeout.failure)
        assertContains(timeout.message.orEmpty(), "Timed out after")
        assertContains(timeout.message.orEmpty(), "waiting for ${AgentBusinessRoutes.submit.id} response")
        assertContains(timeout.message.orEmpty(), missing.seen.single().requestId)
        assertTrue(missing.seen.single().nonReplayable)
    }

    @Test fun proxyDiagnosticsReadAtMost512BytesEvenWhenReadsAreFragmented() = runTest {
        val route = GlobalBusinessRoutes.validateDirectory
        val prefix = "proxy gateway error\n".padEnd(512, '#')
        for (status in listOf(200, 502, 503, 504)) {
            val proxy = Script { _, request ->
                reply(request, prefix + "outside diagnostic budget", status, "text/html", split = 13)
            }
            val failure = assertFailsWith<BusinessCallException> {
                proxy.http.unary(route, Unit, directory) { false }
            }
            val message = failure.message.orEmpty()
            assertContains(message, "[${route.id}]")
            assertContains(message, "HTTP $status (text/html)")
            assertContains(message, if (status == 200) "expected Content-Type" else "expected HTTP 200")
            assertContains(message, prefix)
            assertFalse("outside diagnostic budget" in message)
            assertContains(message, proxy.seen.single().requestId)
            assertTrue(proxy.replies.single().closed)
        }
    }

    @Test fun preservesEngineAndDecodeCausesAndPerAttemptRequestId() = runTest {
        val route = GlobalBusinessRoutes.validateDirectory
        val engine = IllegalStateException("Connection reset by peer")
        val transport = Script { _, _ -> throw BusinessTransportUnavailable("Connect failed", engine) }
        val failure = assertFailsWith<BusinessCallException> { transport.http.unary(route, Unit, directory) { false } }
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it === engine })
        assertContains(failure.message.orEmpty(), "Connect failed")
        assertContains(failure.message.orEmpty(), "IllegalStateException: Connection reset by peer")
        assertContains(failure.message.orEmpty(), transport.seen.single().requestId)

        val badJson = Script { _, request -> reply(request, "not JSON") }
        val decode = assertFailsWith<BusinessCallException> { badJson.http.unary(route, Unit, directory) }
        assertContains(decode.message.orEmpty(), "Could not decode JSON response (HTTP 200)")
        assertContains(decode.message.orEmpty(), badJson.seen.single().requestId)
        assertIs<IllegalArgumentException>(decode.cause)
    }

    @Test fun validationRejectionPreservesRaw422DetailsWithoutRetry() = runTest {
        val route = GlobalBusinessRoutes.compareAndSetFrontendSettings
        val settings = CliFrontendSettings()
        val rejected = Script { _, request ->
            val error = BusinessError(
                BusinessErrorCode.INVALID_SETTINGS, request.requestId, BusinessEffect.NotApplied,
                JsonPrimitive("backend validation detail: exchange unavailable"),
            )
            reply(request, BusinessJson.encode(BusinessError.serializer(), error), 422)
        }
        val failure = assertFailsWith<BusinessCallException> {
            rejected.http.unary(route, Unit, BusinessRequests.CompareAndSet(settings, settings))
        }
        for (part in listOf("[${route.id}]", "HTTP 422 INVALID_SETTINGS", "effect=NotApplied",
            "details=\"backend validation detail: exchange unavailable\"", rejected.seen.single().requestId,
        )) assertContains(failure.message.orEmpty(), part)
    }

    @Test fun queryRetryOnlyOnTransientFailureAndSameOwner() = runTest {
        val query = GlobalBusinessRoutes.validateDirectory
        val result = DirectoryValidationResult.Directory("/fixture")
        val script = Script { n, request ->
            assertEquals("/api/directories/validate", request.target)
            if (n == 0) errorReply(request, BusinessErrorCode.UNAVAILABLE) else reply(request, query.encodeValue(result))
        }
        assertEquals(result, script.http.unary(query, Unit, directory))
        assertEquals(script.seen[0].body, script.seen[1].body)
        assertTrue(script.seen[0].requestId != script.seen[1].requestId)
        assertTrue(script.seen.all { it.commandNonce == null })
        val changed = Script { _, req -> errorReply(req, BusinessErrorCode.UNAVAILABLE) }
        val rejection = assertFailsWith<BusinessCallException> { changed.http.unary(query, Unit, directory) { false } }
        assertEquals(BusinessErrorCode.UNAVAILABLE, assertIs<BusinessCallFailure.Reported>(rejection.failure).error.code)
        assertEquals(1, changed.seen.size)
    }

    @Test fun explicitCommandsHaveIndependentNonceAndPreAdmissionRejectionsAreUnconfirmed() = runTest {
        val script = Script { _, request -> reply(request, "", status = 204) }
        repeat(2) { script.http.unary(AgentBusinessRoutes.submit, id, BusinessRequests.Submit(emptyList())) }
        val expected = Regex("[1-9][0-9]*\\.[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
        assertTrue(script.seen.all { r ->
            r.commandNonce?.let { expected.matches(it) && it.substringAfter('.') != r.requestId && it !in r.toString() } == true
        })
        assertEquals(2, script.seen.map { it.commandNonce }.toSet().size)
        for (code in listOf(BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED, BusinessErrorCode.UNAVAILABLE, BusinessErrorCode.UNAUTHENTICATED)) {
            // Even an old/incorrect intermediary hint of NotApplied cannot rule out the first attempt.
            val error = Script { _, request -> errorReply(request, code, BusinessEffect.NotApplied) }
            var observed: BusinessCallException? = null
            val failure = assertFailsWith<BusinessCallException> {
                error.http.withFailureObserver { observed = it }
                    .unary(AgentBusinessRoutes.submit, id, BusinessRequests.Submit(emptyList()))
            }
            assertEquals(BusinessCallFailure.Unconfirmed, failure.failure)
            assertEquals(code, observed?.reportedError?.code)
            assertContains(failure.message.orEmpty(), "HTTP ${code.status} $code")
            assertContains(failure.message.orEmpty(), error.seen.single().requestId)
            assertEquals(1, error.seen.size)
        }
        val snapshots = Script { _, r -> reply(r, stateFrame, contentType = BusinessSseContentType) }
        assertEquals(AgentStateSnapshot.AssistantMessage, snapshots.http.snapshots(AgentBusinessRoutes.getStateFlow, id, Unit).first())
        assertNull(snapshots.seen.single().commandNonce)
    }

    @Test fun errorsNeedCorrelationStatusAndBoundedStructuredBody() = runTest {
        for (respond in listOf<(BusinessHttpRequest) -> Reply>(
            { reply(it, "{\"code\":\"AGENT_NOT_ACTIVE\",\"requestId\":\"not-the-current-call\",\"effect\":\"not_applied\"}", 409) },
            { reply(it, BusinessJson.encode(BusinessError.serializer(), BusinessError(BusinessErrorCode.AGENT_NOT_ACTIVE, it.requestId)), 503) },
            { reply(it, BusinessJson.encode(BusinessError.serializer(), BusinessError(BusinessErrorCode.AGENT_NOT_ACTIVE, it.requestId)), 409,
                contentType = "text/html") },
            { reply(it, """{"code":"AGENT_NOT_ACTIVE","requestId":"${it.requestId}","details":"${"a".repeat(16384)}"}""", 409) },
            { errorReply(it, BusinessErrorCode.TURN_BUSY) }, // valid error shape, but not an A15 result
        )) {
            val script = Script { _, req -> respond(req) }
            assertEquals(BusinessCallFailure.Unconfirmed, assertFailsWith<BusinessCallException> {
                script.http.unary(AgentBusinessRoutes.submit, id, BusinessRequests.Submit(emptyList()))
            }.failure)
            assertEquals(1, script.seen.size)
            assertTrue(script.replies.single().closed)
        }
        val authoritative = Script { _, req -> errorReply(req, BusinessErrorCode.AGENT_NOT_ACTIVE, BusinessEffect.NotApplied) }
        val report = assertIs<BusinessCallFailure.Reported>(assertFailsWith<BusinessCallException> {
            authoritative.http.unary(AgentBusinessRoutes.submit, id, BusinessRequests.Submit(emptyList()))
        }.failure).error
        assertEquals(BusinessErrorCode.AGENT_NOT_ACTIVE, report.code)
        assertEquals(BusinessEffect.NotApplied, report.effect)
    }

    @Test fun immediatelyClosingSnapshotsPauseRatherThanLoopDespiteReceivingFirstValues() = runTest {
        val script = Script { _, req -> reply(req, stateFrame, contentType = BusinessSseContentType, split = 1) }
        val values = mutableListOf<AgentStateSnapshot>()
        val failure = assertFailsWith<BusinessCallException> {
            script.http.snapshots(AgentBusinessRoutes.getStateFlow, id, Unit).toList(values)
        }
        assertEquals(BusinessCallFailure.Unconfirmed, failure.failure)
        assertContains(failure.message.orEmpty(), "Unexpected EOF")
        assertContains(failure.message.orEmpty(), script.seen.last().requestId)
        assertEquals(BusinessSseMaxConsecutiveFailures, values.size)
        assertEquals(BusinessSseMaxConsecutiveFailures, script.seen.size)
        assertTrue(script.replies.all { it.closed })
    }

    @Test fun firstSnapshotTimeoutAndCredentialTerminalDoNotLoopForever() = runTest {
        val quiet = Script { _, req -> reply(req, BusinessSseKeepalive, contentType = BusinessSseContentType, stall = true) }
        assertFailsWith<BusinessCallException> { quiet.http.snapshots(AgentBusinessRoutes.getStateFlow, id, Unit).first() }
        assertEquals(BusinessSseMaxConsecutiveFailures, quiet.seen.size)
        assertTrue(quiet.replies.all { it.closed })

        val revoked = Script { _, req ->
            val error = BusinessSse.frame(BusinessSseEvent.Error, BusinessError.serializer(), BusinessError(BusinessErrorCode.UNAUTHENTICATED, req.requestId))
            reply(req, stateFrame + error, contentType = BusinessSseContentType)
        }
        val values = mutableListOf<AgentStateSnapshot>()
        val failure = assertFailsWith<BusinessCallException> { revoked.http.snapshots(AgentBusinessRoutes.getStateFlow, id, Unit).toList(values) }
        assertEquals(listOf<AgentStateSnapshot>(AgentStateSnapshot.AssistantMessage), values)
        assertEquals(BusinessErrorCode.UNAUTHENTICATED, assertIs<BusinessCallFailure.Reported>(failure.failure).error.code)
        assertEquals(1, revoked.seen.size)
    }

    @Test fun textCursorTracksOnlyAppliedBytesAndNeverRetargets() = runTest {
        val route = AgentBusinessRoutes.followText
        val first = BusinessSse.frame(BusinessSseEvent.Text, route.responseSerializer, "a中🙂")
        val next = BusinessSse.frame(BusinessSseEvent.Text, route.responseSerializer, "\r\n终")
        val script = Script { n, req ->
            assertTrue(req.target.startsWith("/api/agents/37/outputs/9007199254740997/parts/AAAAAAAAAAAAAAAAAAAAAA?offset="))
            assertEquals(if (n == 0) "0" else "8", req.target.substringAfterLast('='))
            reply(req, if (n == 0) first + next.dropLast(2) else next + next, contentType = BusinessSseContentType, split = 1)
        }
        val chunks = mutableListOf<Pair<UInt, String>>()
        script.http.followText(output, { chunks.size < 2 }) { from, text -> chunks.add(from to text) }
        assertEquals(listOf(0u to "a中🙂", 8u to "\r\n终"), chunks)
        assertEquals(2, script.seen.size)
        assertTrue(script.replies.all { it.closed })
    }

    @Test fun textLimitsAndConsumerFailureDoNotBecomeTransportRetry() = runTest {
        val route = AgentBusinessRoutes.followText
        val tooLong = BusinessSse.frame(BusinessSseEvent.Text, route.responseSerializer, "a".repeat(16 * 1024 + 1))
        val tooBig = Script { _, req -> reply(req, tooLong, contentType = BusinessSseContentType) }
        assertFailsWith<BusinessCallException> { tooBig.http.followText(output, { true }) { _, _ -> error("oversize applied") } }
        assertEquals(1, tooBig.seen.size)
        val valid = Script { _, req ->
            reply(req, BusinessSse.frame(BusinessSseEvent.Text, route.responseSerializer, "valid"), contentType = BusinessSseContentType)
        }
        val downstream = BusinessTransportUnavailable()
        val failed = assertFailsWith<BusinessTransportUnavailable> {
            valid.http.followText(output, { true }) { _, _ -> throw downstream }
        }
        assertEquals(downstream, failed)
        assertEquals(1, valid.seen.size)
    }

    @Test fun oauthEofReloadsSameRefAndDoesNotRestartWhenTerminal() = runTest {
        val route = GlobalBusinessRoutes.observeOAuthAttempt
        val ref = AttemptRef("AAAAAAAAAAAAAAAAAAAAAA")
        val pending = BusinessSse.frame(BusinessSseEvent.Snapshot, route.responseSerializer, OAuthAttemptState.Processing)
        val script = Script { n, req ->
            assertEquals("/api/oauth/attempts/${ref.value}" + if (n == 0) "/changes" else "", req.target)
            assertEquals("GET", req.method.name)
            if (n == 0) reply(req, pending, contentType = BusinessSseContentType)
            else reply(req, GlobalBusinessRoutes.getOAuthAttempt.encodeValue(OAuthAttemptState.OutcomeUnknown))
        }
        assertEquals(listOf(OAuthAttemptState.Processing, OAuthAttemptState.OutcomeUnknown), script.http.oauthAttemptStates(ref).toList())
        assertEquals(2, script.seen.size)
    }

    private class Script(private val open: suspend (Int, BusinessHttpRequest) -> Reply) : BusinessHttpTransport {
        val seen = mutableListOf<BusinessHttpRequest>()
        val replies = mutableListOf<Reply>()
        val http = businessHttpClient(this)
        override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
            val attempt = seen.size
            seen.add(request)
            return open(attempt, request).also(replies::add)
        }
    }

    private class Reply(
        override val status: Int, override val contentType: String?, override val requestId: String?,
        private val bytes: ByteArray, private val split: Int, private val stall: Boolean,
    ) : BusinessHttpReply {
        private var at = 0
        var closed = false
            private set
        override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
            if (at == bytes.size) {
                if (stall) awaitCancellation()
                return -1
            }
            val count = minOf(split, length, bytes.size - at)
            bytes.copyInto(destination, offset, at, at + count)
            at += count
            return count
        }
        override fun close() { closed = true }
    }

    private fun reply(
        req: BusinessHttpRequest, text: String, status: Int = 200, contentType: String = BusinessJsonContentType,
        split: Int = Int.MAX_VALUE, stall: Boolean = false,
    ) = Reply(status, contentType, req.requestId, text.encodeToByteArray(), split, stall)

    private fun errorReply(request: BusinessHttpRequest, code: BusinessErrorCode, effect: BusinessEffect? = null) = reply(
        request, BusinessJson.encode(BusinessError.serializer(), BusinessError(code, request.requestId, effect)), code.status,
    )
}
