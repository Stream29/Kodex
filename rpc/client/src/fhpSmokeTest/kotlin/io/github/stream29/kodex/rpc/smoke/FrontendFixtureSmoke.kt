package io.github.stream29.kodex.rpc.smoke

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpStatelessSessionBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.rpc.models.streamingCursor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

internal class FrontendFixtureSmoke(
    private val http: BusinessHttpClient,
    private val command: suspend (String) -> String,
) {
    private val agent = AgentId(37)
    private val kernel = httpAgentBusiness(http)
    private val nonce = 9_007_199_254_740_997L
    private val directory = DirectoryQuery(".", ".", "fixture")
    private val state = kernel.observeTurnState(agent)

    private suspend fun submit(content: List<ContentItem>) =
        kernel.submit(agent, TurnControlRequests.Submit(Uuid.random().toString(), content))

    private suspend fun status(field: String): Int = Json.parseToJsonElement(command("status"))
        .jsonObject.getValue(field).jsonPrimitive.int

    private suspend fun eventually(field: String, check: (Int) -> Boolean) = withTimeout(7.seconds) {
        while (!check(status(field))) delay(40)
    }

    suspend fun directoriesAndCatalogSse() = withTimeout(20.seconds) {
        val list = assertIs<DirectoryListResult.Directories>(http.unary(GlobalBusinessRoutes.listDirectories, Unit, directory))
        assertEquals("目录", list.children.single { it.name == "目录" }.name)
        assertIs<DirectoryValidationResult.Directory>(http.unary(GlobalBusinessRoutes.validateDirectory, Unit, directory))
        assertEquals(
            DirectoryQueryFailure.NotDirectory,
            assertIs<DirectoryValidationResult.Failure>(
                http.unary(GlobalBusinessRoutes.validateDirectory, Unit, directory.copy(path = "missing")),
            ).reason,
        )
        val initialCancels = status("listCancelled")
        command("block-list")
        try {
            val blocked = launch { http.unary(GlobalBusinessRoutes.listDirectories, Unit, directory) }
            eventually("listWaiting") { it == 1 }
            val group = httpStatelessSessionBusiness(http).observeSessionCatalog()
            val groupFirst = CompletableDeferred<Long>()
            val groupJob = launch { group.collect { groupFirst.complete(it) } }
            assertEquals(nonce, groupFirst.await())
            assertIs<DirectoryValidationResult.Directory>(http.unary(GlobalBusinessRoutes.validateDirectory, Unit, directory))
            blocked.cancelAndJoin()
            eventually("listCancelled") { it == initialCancels + 1 }
            assertEquals(1, status("groupReaders"))
            groupJob.cancelAndJoin()
            eventually("groupReaders") { it == 0 }
        } finally {
            command("release-list")
        }
        assertEquals(0, status("nonCommandNonceHeaders"))
    }

    suspend fun droppedCommandReceipt(expectTransparentReplay: Boolean) = withTimeout(20.seconds) {
        // Establish business traffic before the dropped ACK, including a successful no-op write.
        submit(emptyList())
        val accepted = status("accepted")
        val completed = status("completed")
        val httpAttempts = status("submitAttempts")
        val missingNonces = status("submitMissingNonces")
        val requestIds = status("submitDistinctRequestIds")
        command("hold-work")
        try {
            command("drop-submit")
            val request = TurnControlRequests.Submit(Uuid.random().toString(), listOf(ContentItem.InputText("isolated smoke")))
            if (expectTransparentReplay) {
                assertEquals(request.commandId, kernel.submit(agent, request).commandId)
            } else {
                val failure = assertFailsWith<BusinessCallException> { kernel.submit(agent, request) }
                assertEquals(BusinessCallFailure.Unconfirmed, failure.failure)
            }
            assertEquals(accepted + 1, status("accepted"))
            assertEquals(completed, status("completed"))
            assertEquals(nonce, kernel.observeHead(agent).first().revertClock.value)
        } finally {
            command("release-work")
        }
        eventually("completed") { it == completed + 1 }
        assertEquals(accepted + 1, status("accepted"))
        val attempts = if (expectTransparentReplay) 2 else 1
        assertEquals(httpAttempts + attempts, status("submitAttempts"))
        assertEquals(missingNonces + attempts, status("submitMissingNonces"))
        assertEquals(requestIds + 1, status("submitDistinctRequestIds"))
    }

    suspend fun explicitCommands() = withTimeout(20.seconds) {
        val accepted = status("accepted")
        val completed = status("completed")
        val httpAttempts = status("submitAttempts")
        val missingNonces = status("submitMissingNonces")
        val requestIds = status("submitDistinctRequestIds")
        repeat(2) {
            submit(listOf(ContentItem.InputText("explicit smoke")))
        }
        assertEquals(httpAttempts + 2, status("submitAttempts"))
        assertEquals(missingNonces + 2, status("submitMissingNonces"))
        assertEquals(requestIds + 2, status("submitDistinctRequestIds"))
        assertEquals(accepted + 2, status("accepted"))
        eventually("completed") { it == completed + 2 }
        assertEquals(0, status("nonCommandNonceHeaders"))
    }

    suspend fun stateRecoveryAndIsolation() = withTimeout(20.seconds) {
        command("restore-state")
        val before = status("stateOpened")
        try {
            val independent = CompletableDeferred<TurnState>()
            val otherState = launch { state.collect { independent.complete(it) } }
            val active = assertIs<TurnState.Active>(independent.await())
            command("eof-state")
            val samples = mutableListOf<TurnState>()
            val failure = assertFailsWith<BusinessCallException> { state.toList(samples) }
            assertEquals(BusinessCallFailure.Transient, failure.failure)
            assertEquals(listOf(active), samples)
            assertEquals(before + 2, status("stateOpened"))
            command("retire-content")
            assertIs<DirectoryValidationResult.Directory>(http.unary(GlobalBusinessRoutes.validateDirectory, Unit, directory))
            assertTrue(otherState.isActive)
            assertEquals(TurnState.NotActive, state.first())
            assertEquals(before + 3, status("stateOpened"))
            eventually("stateReaders") { it == 1 }
            otherState.cancelAndJoin()
            eventually("stateReaders") { it == 0 }
        } finally {
            command("restore-state")
        }
    }

    suspend fun halfFrameAndOwnership() = withTimeout(20.seconds) {
        command("restore-state")
        val active = assertIs<TurnState.Active>(state.first())
        val cursor = checkNotNull(assertIs<TurnPhase.RequestLlm>(active.phase).stream).streamingCursor()
        val tears = status("contentTears")
        command("tear-content")
        try {
            val deltas = mutableListOf<StreamingDelta>()
            val torn = assertFailsWith<BusinessCallException> {
                kernel.observeStreamingContent(agent, cursor).collect { frame ->
                    when (frame) {
                        is StreamingContentFrame.Snapshot -> assertEquals(cursor, frame.cursor)
                        is StreamingContentFrame.Deltas -> {
                            assertEquals(cursor.copy(offset = deltas.size.toULong()), frame.cursor)
                            deltas.addAll(frame.deltas)
                        }
                    }
                }
            }
            assertEquals(BusinessCallFailure.Transient, torn.failure)
            assertEquals(2, deltas.size)
            val next = cursor.copy(offset = deltas.size.toULong())
            kernel.observeStreamingContent(agent, next).first { frame ->
                when (frame) {
                    is StreamingContentFrame.Snapshot -> assertEquals(next, frame.cursor)
                    is StreamingContentFrame.Deltas -> {
                        assertEquals(cursor.copy(offset = deltas.size.toULong()), frame.cursor)
                        deltas.addAll(frame.deltas)
                    }
                }
                deltas.size >= 4
            }
            assertEquals(4, deltas.size)
            assertEquals(
                listOf(1 to "a中🙂", 2 to "\r\n终"),
                deltas.mapIndexedNotNull { index, delta ->
                    (delta as? StreamingDelta.MessageDelta)?.let { index to it.text }
                },
            )
            assertEquals(tears + 1, status("contentTears"))
            command("retire-content")
            assertEquals(TurnState.NotActive, state.first())
            val rejected = assertFailsWith<BusinessCallException> {
                kernel.observeStreamingContent(agent, cursor.copy(offset = 2uL)).first()
            }
            assertEquals(BusinessErrorCode.STREAM_NOT_CURRENT, assertIs<BusinessCallFailure.Reported>(rejected.failure).error.code)
        } finally {
            command("restore-state")
        }
    }

    suspend fun structuredFailures() = withTimeout(20.seconds) {
        val start = status("stateOpened")
        command("before-state-error")
        suspend fun requireMissingAgent(block: suspend () -> Unit) {
            val failure = assertFailsWith<BusinessCallException> { block() }
            assertEquals(BusinessErrorCode.AGENT_NOT_FOUND, assertIs<BusinessCallFailure.Reported>(failure.failure).error.code)
        }
        requireMissingAgent { state.collect { error("Unexpected snapshot before refusal") } }
        assertEquals(start + 1, status("stateOpened"))
        command("after-state-error")
        val seen = mutableListOf<TurnState>()
        requireMissingAgent { state.toList(seen) }
        assertEquals(1, seen.size)
        assertEquals(start + 2, status("stateOpened"))
    }
}
