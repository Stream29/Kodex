package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestion
import io.github.stream29.kodex.acp.contract.AcpAskUserQuestionAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserSnapshot
import io.github.stream29.kodex.acp.contract.AcpAskUserSource
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitPage
import io.github.stream29.kodex.acp.contract.AcpCommitRecord
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAcpBusiness
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpAgentPreview
import io.github.stream29.kodex.rpc.contract.http.AcpBusinessRoutes as Acp
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as Agent
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

private const val QuestionJson = """{"questions":[{"id":"q1","header":"Topic","question":"How?","isSecret":true}]}"""
private const val MultiSelectJson = """{"questions":[{"id":"q1","header":"Topic","question":"How?","isSecret":true,"isMultiSelect":true}]}"""
private const val AnswerJson = """{"answers":{"q1":{"answers":["One","Two"]}}}"""
private val askArgs = AcpAskUserArgs(listOf(AcpAskUserQuestion("q1", "Topic", "How?", isSecret = true)))
private val askAnswer = AcpAskUserAnswer(mapOf("q1" to AcpAskUserQuestionAnswer(listOf("One", "Two"))))
private val askCreatedAt = Instant.parse("2026-12-06T00:00:00Z")
private val askEntry = AcpAskUserEntry(1, askArgs, source = AcpAskUserSource.KodexAsk, createdAt = askCreatedAt)
private val acpAndAgent = mapOf("KODEX_ACP_SESSION_ID" to " 7 ", "KODEX_AGENT_ID" to "4")

val cliAskTest by testSuite {
    test("ACP create uses ambient ACP before ambient Agent and returns without awaiting") {
        val http = AskHttp()
        val receipt = http.runAsk("create", "--json", MultiSelectJson, env = acpAndAgent).jsonObject
        assertEquals(JsonPrimitive(1), receipt["ask_id"])
        assertEquals(JsonPrimitive("kodex_ask"), receipt["source"])
        val expected = askArgs.copy(questions = askArgs.questions.map { it.copy(isMultiSelect = true) })
        assertEquals<Triple<String, Any?, Any?>>(
            Triple(Acp.createAcpAskUser.id, BusinessParameters.AcpSession(AcpSessionId(7)), BusinessRequests.CreateAcpAsk(expected)),
            http.calls.single(),
        )
    }

    test("ACP wait signals synchronous delivery, awaits the created ID, and prints only the answer") {
        val stdout = mutableListOf<String>()
        val http = AskHttp(beforeAnswer = { assertTrue(stdout.isEmpty(), "Wait must not print a receipt before the answer") })
        val answer = http.runAsk(
            "create", "--wait", "--stdin", "--acp-session", "8",
            env = acpAndAgent, stdin = QuestionJson, stdout = stdout,
        )
        assertEquals(AcpContractJson.parseToJsonElement(AnswerJson), answer)
        assertEquals<List<Triple<String, Any?, Any?>>>(
            listOf(
                Triple(Acp.createAcpAskUser.id, BusinessParameters.AcpSession(AcpSessionId(8)), BusinessRequests.CreateAcpAsk(askArgs, true)),
                Triple(Acp.awaitAcpAskUserAnswer.id, BusinessParameters.AcpAsk(AcpSessionId(8), 1), Unit),
            ),
            http.calls,
        )
    }

    test("ACP list and get use only the latest ask snapshot, even after an explicit stop") {
        val http = AskHttp()
        val native = askEntry.copy(askId = 2, answer = askAnswer, source = AcpAskUserSource.AcpNative)
        http.snapshot = listOf(askEntry, native)
        http.stopped = true
        val list = http.runAsk("list", env = acpAndAgent).jsonArray
        assertEquals(listOf(1, 2).map(::JsonPrimitive), list.map { it.jsonObject["ask_id"] })
        assertEquals(list.last(), http.runAsk("get", "2", "--acp-session", "7"))

        assertContains(assertFailsWith<IllegalStateException> {
            http.runAsk("get", "3", env = acpAndAgent)
        }.message.orEmpty(), "not found in ACP session 7")
        http.snapshot = null
        assertTrue(http.runAsk("list", env = acpAndAgent).jsonArray.isEmpty())

        val query = BusinessRequests.QueryAcpCommits(0, Int.MAX_VALUE, setOf(AcpCommitType.AskUserSnapshot), AcpCommitDirection.Desc, 1)
        assertEquals<List<Triple<String, Any?, Any?>>>(
            List(4) { Triple(Acp.queryCommits.id, BusinessParameters.AcpSession(AcpSessionId(7)), query) },
            http.calls,
        )
    }

    test("ACP answer submits contract JSON by ask ID and returns an acceptance receipt") {
        val http = AskHttp()
        val result = http.runAsk("answer", "1", "--stdin", env = acpAndAgent, stdin = AnswerJson).jsonObject
        assertEquals(JsonPrimitive(true), result["ok"])
        assertEquals(
            CliToolJson.parseToJsonElement("""{"acp_session_id":7,"ask_id":1,"accepted":true}"""),
            result["result"],
        )
        assertEquals<Triple<String, Any?, Any?>>(
            Triple(Acp.submitAcpAskUserAnswer.id, BusinessParameters.AcpAsk(AcpSessionId(7), 1), BusinessRequests.SubmitAcpAnswer(askAnswer)),
            http.calls.single(),
        )
    }

    test("explicit --agent overrides ACP context for built-in create and answer") {
        val http = AskHttp()
        val agent = AgentId(0)
        val target = BusinessParameters.Agent(agent)
        val args = CliToolJson.decodeFromString(RequestUserInputArgs.serializer(), QuestionJson)
        val answer = CliToolJson.decodeFromString(RequestUserInputResponse.serializer(), AnswerJson)
        val created = http.runAsk("create", "--agent", "0", "--json", QuestionJson, env = acpAndAgent)
        assertEquals(AskUserEntry(AskId(1), args, createdAt = askCreatedAt), CliToolJson.decodeFromJsonElement(AskUserEntry.serializer(), created))
        val receipt = http.runAsk("answer", "-a", "0", "1", "--json", AnswerJson, env = acpAndAgent).jsonObject
        assertEquals(CliToolJson.parseToJsonElement("""{"agent_id":0,"ask_id":1,"accepted":true}"""), receipt["result"])
        assertEquals<List<Triple<String, Any?, Any?>>>(
            listOf(
                Triple(Agent.keepAgentAlive.id, target, Unit),
                Triple(Agent.createAskUser.id, target, BusinessRequests.CreateAsk(args)),
                Triple(Agent.keepAgentAlive.id, target, Unit),
                Triple(Agent.submitAskUserAnswer.id, BusinessParameters.Ask(agent, AskId(1)), BusinessRequests.SubmitAnswer(answer)),
            ),
            http.calls,
        )
    }

    test("invalid ACP targets, conflicting explicit targets, and --wait on a built-in target fail before RPC") {
        val cases = listOf(
            Triple(listOf("list", "--acp-session", "0"), acpAndAgent, "Session ID must be positive"),
            Triple(listOf("list", "--agent", "0", "--acp-session", "7"), acpAndAgent, "cannot be used together"),
            Triple(listOf("list"), acpAndAgent + ("KODEX_ACP_SESSION_ID" to "0"), "Invalid KODEX_ACP_SESSION_ID"),
            Triple(listOf("create", "--wait", "--stdin", "--agent", "0"), acpAndAgent, "--wait requires an ACP session"),
            Triple(listOf("create", "--wait", "--stdin"), mapOf("KODEX_AGENT_ID" to "4"), "--wait requires an ACP session"),
            Triple(listOf("answer", "1", "--stdin"), mapOf("KODEX_AGENT_ID" to "4"), "Specify --agent"),
        )
        for ((args, env, diagnostic) in cases) {
            val output = mutableListOf<String>()
            val exit = dispatchCliWithToolRpc(
                arguments = listOf("ask") + args,
                output = { message, isError ->
                    assertTrue(isError)
                    output += message
                },
                env = env::get,
                resolveBackend = { error("Invalid ask command opened backend") },
                executeLeaf = { _, _ -> error("Invalid ask command reached execution") },
            )
            assertNotEquals(0, exit)
            assertContains(output.single(), diagnostic)
        }
    }
}

private suspend fun AskHttp.runAsk(
    vararg args: String,
    env: Map<String, String> = emptyMap(),
    stdin: String? = null,
    stdout: MutableList<String> = mutableListOf(),
): JsonElement {
    val services = object : FrontendBusiness {
        override val agent = httpAgentBusiness(this@runAsk, httpAgentPreview(this@runAsk))
        override val acp = httpAcpBusiness(this@runAsk)
        override val global: GlobalBusiness get() = error("Ask must not use global business")
    }
    val code = dispatchCliWithToolRpc(
        arguments = listOf("ask") + args,
        output = { message, isError -> if (isError) error("Unexpected stderr: $message") else stdout += message },
        env = env::get,
        resolveBackend = { CloudBackendConfig("https://test.invalid", "fixture-token") },
        openServices = { _, use -> use(services) },
        executeTool = { command, business ->
            executeCliToolCommand(
                command, business, env::get,
                readStdin = { checkNotNull(stdin) { "Unexpected stdin read" } },
                writeStdout = { stdout += it },
                writeStderr = { error("Unexpected stderr: $it") },
            )
        },
        executeLeaf = { leaf, invokeTool -> invokeTool(assertIs<KodexToolLeafCommand>(leaf)) },
    )
    assertEquals(0, code)
    return CliToolJson.parseToJsonElement(stdout.single())
}

private class AskHttp(private val beforeAnswer: () -> Unit = {}) : BusinessHttpClient {
    val calls = mutableListOf<Triple<String, Any?, Any?>>()
    var snapshot: List<AcpAskUserEntry>? = null
    var stopped = false

    override suspend fun <P, B, R> unary(
        route: BusinessHttpRoute<P, B, R>, parameters: P, body: B, mayRetry: () -> Boolean,
    ): R {
        calls += Triple(route.id, parameters, body)
        @Suppress("UNCHECKED_CAST") // The route descriptors fix the result types.
        return when (route.id) {
            Acp.createAcpAskUser.id -> askEntry.copy(arguments = assertIs<BusinessRequests.CreateAcpAsk>(body).arguments)
            Acp.submitAcpAskUserAnswer.id -> askEntry.copy(answer = assertIs<BusinessRequests.SubmitAcpAnswer>(body).answers)
            Acp.queryCommits.id -> AcpCommitPage(buildList {
                snapshot?.let {
                    add(AcpCommitRecord(
                        12, AcpCommitType.AskUserSnapshot, askCreatedAt,
                        AcpContractJson.encodeToString(AcpAskUserSnapshot.serializer(), AcpAskUserSnapshot(it)),
                    ))
                }
                if (stopped) add(AcpCommitRecord(13, AcpCommitType.Stopped, askCreatedAt, """{"reason":"user_stop"}"""))
            }.filter { it.type in assertIs<BusinessRequests.QueryAcpCommits>(body).types }.takeLast(1))
            Agent.keepAgentAlive.id, Agent.submitAskUserAnswer.id -> Unit
            Agent.createAskUser.id -> AskUserEntry(AskId(1), assertIs<BusinessRequests.CreateAsk>(body).arguments, createdAt = askCreatedAt)
            else -> error("Unexpected route: ${route.id}")
        } as R
    }

    override fun <P, B, R> snapshots(route: BusinessHttpRoute<P, B, R>, parameters: P, body: B): Flow<R> = flow {
        check(route.id == Acp.awaitAcpAskUserAnswer.id) { "Unexpected snapshot route: ${route.id}" }
        calls += Triple(route.id, parameters, body)
        beforeAnswer()
        @Suppress("UNCHECKED_CAST") // This route emits a single AcpAskUserAnswer.
        emit(askAnswer as R)
    }

    override fun oauthAttemptStates(ref: AttemptRef) = error("Ask must not use OAuth")
    override suspend fun followText(
        start: BusinessParameters.Output, isCurrent: () -> Boolean, apply: (offset: UInt, text: String) -> Unit,
    ): Unit = error("Ask must not follow text")
}
