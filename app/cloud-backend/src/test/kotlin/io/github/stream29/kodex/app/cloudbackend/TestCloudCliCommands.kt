package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliMcpServerDetail
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.ktor.client.HttpClient
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlResultJson
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Borrows the fixture's HTTP client, including its TLS trust configuration. */
internal class TestCloudCliCommands(
    private val client: HttpClient,
    private val baseUrl: String,
    private val bearer: String,
    private val protocolVersion: String = TestBusinessProtocolVersion,
) {
    suspend fun run(vararg args: String, source: SessionSpawnSource? = null, stdin: String? = null): TestCloudCliReply {
        val response = client.post(baseUrl + BusinessHttpPrefix + CliWireProtocol.Path) {
            bearerAuth(bearer)
            header(BusinessProtocolHeader, protocolVersion)
            source?.let {
                header(CliWireProtocol.AgentIdHeader, it.agentId.value.toString())
                header(CliWireProtocol.InvocationIdHeader, it.invocationId)
            }
            contentType(ContentType.Application.Json)
            setBody(CliWireProtocol.encodeRequest(CliInvocation.Command(args.toList(), tty = false, stdin = stdin)))
        }
        return response.cliReply()
    }

    suspend fun querySql(sql: String): AgentSqlQueryResult {
        val reply = run("agent", "sql", "--stdin", stdin = sql)
        assertEquals(HttpStatusCode.OK, reply.status, reply.body)
        val result = AgentSqlResultJson.decodeFromString(AgentSqlQueryResult.serializer(), reply.body)
        assertEquals(if (result.error == null) 0 else 1, reply.exitCode, reply.body)
        return result
    }

    suspend fun mcpStatus(server: String): CliMcpServerDetail =
        run("mcp", "status", server).decode(CliMcpServerDetail.serializer())

    suspend fun callMcpTool(server: String, tool: String, arguments: JsonObject): CallToolResult =
        run(server, tool, "--json", arguments.toString()).decode(CallToolResult.serializer())
}

internal suspend fun HttpResponse.cliReply(): TestCloudCliReply =
    TestCloudCliReply(status, headers[CliWireProtocol.ExitCodeHeader]?.toInt(), bodyAsText())

internal fun List<CliStreamFrame>.successfulResult(cursor: CliResumeCursor): String {
    assertEquals(2, size)
    assertEquals(CliStreamFrame.Cursor(cursor), first())
    val result = assertIs<CliStreamFrame.TerminalResult>(last())
    assertEquals(0, result.exitCode, result.stderr)
    assertEquals("", result.stderr)
    return result.stdout
}

internal data class TestCloudCliReply(val status: HttpStatusCode, val exitCode: Int?, val body: String) {
    fun requireSuccess(): String {
        assertEquals(HttpStatusCode.OK, status, body)
        assertEquals(0, exitCode, body)
        return body
    }

    fun <T> decode(serializer: DeserializationStrategy<T>): T =
        Json.decodeFromString(serializer, requireSuccess())

    fun assertBusinessError(code: BusinessErrorCode) {
        assertEquals(code.status, status.value, body)
        assertEquals(1, exitCode, body)
        assertEquals(code.name, body.trim())
    }

    fun operationResult(): JsonObject {
        val envelope = Json.parseToJsonElement(requireSuccess()).jsonObject
        assertTrue(envelope.getValue("ok").jsonPrimitive.boolean, body)
        return envelope.getValue("result").jsonObject
    }

    fun assertOperationRejected(code: String) {
        assertEquals(HttpStatusCode.OK, status, body)
        assertEquals(1, exitCode, body)
        val envelope = Json.parseToJsonElement(body).jsonObject
        assertEquals(false, envelope.getValue("ok").jsonPrimitive.boolean)
        val error = envelope.getValue("error").jsonObject
        assertEquals(code, error.getValue("code").jsonPrimitive.content)
        assertEquals("rejected", error.getValue("outcome").jsonPrimitive.content)
    }

    fun spawnedSubagent(): SubagentSpawnResult.Created {
        val result = operationResult()
        assertTrue(result.getValue("submitted").jsonPrimitive.boolean)
        return SubagentSpawnResult.Created(
            rootAgentId = AgentId(result.getValue("root_agent_id").jsonPrimitive.int),
            parentAgentId = AgentId(result.getValue("parent_agent_id").jsonPrimitive.int),
            agentId = AgentId(result.getValue("agent_id").jsonPrimitive.int),
            completionEventId = result["completion_event_id"]?.jsonPrimitive?.contentOrNull,
        )
    }

    fun successfulAskAnswer(): RequestUserInputResponse {
        val frames = streamFrames()
        val cursor = assertIs<CliStreamFrame.Cursor>(frames.firstOrNull(), body)
        val stdout = frames.successfulResult(assertIs<CliResumeCursor.EventAwait>(cursor.cursor))
        return Json.decodeFromString(RequestUserInputResponse.serializer(), stdout)
    }

    fun streamFrames(): List<CliStreamFrame> {
        assertEquals(HttpStatusCode.OK, status, body)
        assertEquals(null, exitCode, body)
        return body.replace("\r\n", "\n").trimEnd().split("\n\n").mapNotNull { event ->
            val lines = event.lineSequence().filter { it.isNotBlank() && !it.startsWith(':') }.toList()
            if (lines.isEmpty()) return@mapNotNull null
            val name = assertNotNull(lines.singleOrNull { it.startsWith("event:") }, event).substringAfter(':').trimStart()
            val data = assertNotNull(lines.singleOrNull { it.startsWith("data:") }, event).substringAfter(':').trimStart()
            CliWireProtocol.decodeSseEvent(name, data)
        }
    }
}
