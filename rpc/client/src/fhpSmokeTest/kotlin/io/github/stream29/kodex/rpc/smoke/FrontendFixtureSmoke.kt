package io.github.stream29.kodex.rpc.smoke

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.TextKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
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

internal class FrontendFixtureSmoke(
    private val http: BusinessHttpClient,
    private val command: suspend (String) -> String,
) {
    private val agent = BusinessParameters.Agent(AgentId(37))
    private val nonce = 9_007_199_254_740_997L
    private val output = BusinessParameters.Output(agent.agentId, nonce, TextKey("AAAAAAAAAAAAAAAAAAAAAA"), 0u)
    private val directory = DirectoryQuery(".", ".", "fixture")
    private val state = http.snapshots(AgentBusinessRoutes.getStateFlow, agent, Unit)

    private suspend fun status(field: String): Int = Json.parseToJsonElement(command("status"))
        .jsonObject.getValue(field).jsonPrimitive.int

    private suspend fun eventually(field: String, check: (Int) -> Boolean) = withTimeout(7.seconds) {
        while (!check(status(field))) delay(40)
    }

    suspend fun directoriesAndPostSse() = withTimeout(20.seconds) {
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
            // Wasm sends a genuine Cookie-authenticated read-only POST subscription.
            val group = http.snapshots(GlobalBusinessRoutes.getSessionGroupNonceFlow, Unit, BusinessRequests.SessionGroup("目录", "fixture"))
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
        http.unary(AgentBusinessRoutes.submit, agent, BusinessRequests.Submit(emptyList()))
        val accepted = status("accepted")
        val completed = status("completed")
        val httpAttempts = status("submitAttempts")
        val nonces = status("submitDistinctNonces")
        val requestIds = status("submitDistinctRequestIds")
        val handlers = status("submitHandlers")
        val duplicates = status("submitDuplicates")
        command("hold-work")
        try {
            command("drop-submit")
            val failure = assertFailsWith<BusinessCallException> {
                http.unary(AgentBusinessRoutes.submit, agent, BusinessRequests.Submit(listOf(ContentItem.InputText("isolated smoke"))))
            }
            assertEquals(BusinessCallFailure.Unconfirmed, failure.failure)
            assertEquals(accepted + 1, status("accepted"))
            assertEquals(completed, status("completed"))
            assertIs<AgentStateSnapshot.ActiveOutput.Message>(http.unary(AgentBusinessRoutes.getState, agent, Unit))
        } finally {
            command("release-work")
        }
        eventually("completed") { it == completed + 1 }
        assertEquals(accepted + 1, status("accepted"))
        assertEquals(httpAttempts + if (expectTransparentReplay) 2 else 1, status("submitAttempts"))
        assertEquals(nonces + 1, status("submitDistinctNonces"))
        assertEquals(requestIds + 1, status("submitDistinctRequestIds"))
        assertEquals(handlers + 1, status("submitHandlers"))
        assertEquals(duplicates + if (expectTransparentReplay) 1 else 0, status("submitDuplicates"))
        assertEquals(if (expectTransparentReplay) 1 else 0, status("submitTailSamePair"))
        assertEquals(0, status("submitMissingNonces"))
    }

    suspend fun explicitCommands() = withTimeout(20.seconds) {
        val accepted = status("accepted")
        val completed = status("completed")
        val httpAttempts = status("submitAttempts")
        val nonces = status("submitDistinctNonces")
        repeat(2) {
            http.unary(AgentBusinessRoutes.submit, agent, BusinessRequests.Submit(listOf(ContentItem.InputText("explicit smoke"))))
        }
        assertEquals(httpAttempts + 2, status("submitAttempts"))
        assertEquals(nonces + 2, status("submitDistinctNonces"))
        assertEquals(accepted + 2, status("accepted"))
        eventually("completed") { it == completed + 2 }
        assertEquals(0, status("submitMissingNonces"))
        assertEquals(0, status("nonCommandNonceHeaders"))
    }

    suspend fun stateRecoveryAndIsolation() = withTimeout(20.seconds) {
        command("restore-text")
        val before = status("stateOpened")
        try {
            val independent = CompletableDeferred<AgentStateSnapshot>()
            val otherState = launch { state.collect { independent.complete(it) } }
            assertIs<AgentStateSnapshot.ActiveOutput.Message>(independent.await())
            command("eof-state")
            val samples = mutableListOf<AgentStateSnapshot>()
            state.take(2).collect {
                samples.add(it)
                if (samples.size == 1) {
                    command("detach-text")
                    assertEquals(AgentStateSnapshot.AssistantMessage, http.unary(AgentBusinessRoutes.getState, agent, Unit))
                    assertIs<DirectoryValidationResult.Directory>(http.unary(GlobalBusinessRoutes.validateDirectory, Unit, directory))
                    assertTrue(otherState.isActive)
                }
            }
            assertEquals(nonce, assertIs<AgentStateSnapshot.ActiveOutput.Message>(samples.first()).nonce)
            assertEquals(AgentStateSnapshot.AssistantMessage, samples.last())
            assertEquals(before + 3, status("stateOpened"))
            eventually("stateReaders") { it == 1 }
            otherState.cancelAndJoin()
            eventually("stateReaders") { it == 0 }
        } finally {
            command("restore-text")
        }
    }

    suspend fun halfFrameAndOwnership(multiplexed: Boolean = false) = withTimeout(20.seconds) {
        val started = status("textOpened")
        val tearCounter = if (multiplexed) "multiplexedTextTears" else "directTextTears"
        val tears = status(tearCounter)
        command("tear-text")
        val applied = mutableListOf<Pair<UInt, String>>()
        var visible = true
        val second = CompletableDeferred<Unit>()
        coroutineScope {
            val reader = launch {
                http.followText(output, { visible }) { offset, text ->
                    applied.add(offset to text)
                    if (applied.size == 2) second.complete(Unit)
                }
            }
            second.await()
            assertEquals(listOf(0u to "a中🙂", 8u to "\r\n终"), applied)
            assertEquals(started + 2, status("textOpened"))
            assertEquals(8, status("textOffset"))
            assertEquals(tears + 1, status(tearCounter))
            // Second field has independent identity and cursor while the first remains at end.
            val separate = CompletableDeferred<String>()
            val secondaryReader = launch {
                http.followText(output.copy(textKey = TextKey("AAAAAAAAAAAAAAAAAAAAAQ")), { visible }) { offset, text ->
                    assertEquals(0u, offset)
                    separate.complete(text)
                }
            }
            assertEquals("第二字段", separate.await())
            visible = false
            reader.cancelAndJoin()
            secondaryReader.cancelAndJoin()
            command("detach-text")
            assertEquals(AgentStateSnapshot.AssistantMessage, state.first())
            val rejected = assertFailsWith<BusinessCallException> {
                http.followText(output.copy(offset = 8u), { true }) { _, _ -> error("Detached field delivered text") }
            }
            assertEquals(BusinessErrorCode.OUTPUT_NOT_CURRENT, assertIs<BusinessCallFailure.Reported>(rejected.failure).error.code)
            assertEquals(started + 4, status("textOpened"))
        }
        command("restore-text")
    }

    suspend fun structuredFailures() = withTimeout(20.seconds) {
        val start = status("stateOpened")
        command("before-state-error")
        suspend fun requireInactive(block: suspend () -> Unit) {
            val failure = assertFailsWith<BusinessCallException> { block() }
            assertEquals(BusinessErrorCode.AGENT_NOT_ACTIVE, assertIs<BusinessCallFailure.Reported>(failure.failure).error.code)
        }
        requireInactive { state.collect { error("Unexpected snapshot before refusal") } }
        assertEquals(start + 1, status("stateOpened"))
        command("after-state-error")
        val seen = mutableListOf<AgentStateSnapshot>()
        requireInactive { state.toList(seen) }
        assertEquals(1, seen.size)
        assertEquals(start + 2, status("stateOpened"))
    }
}
