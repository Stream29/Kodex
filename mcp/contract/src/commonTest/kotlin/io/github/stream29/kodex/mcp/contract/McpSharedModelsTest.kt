package io.github.stream29.kodex.mcp.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val mcpSharedModelsTest by testSuite {
    val http = McpManagedServerState(
        serverName = "example",
        transport = McpTransportKind.StreamableHttp,
        enabled = true,
        authentication = McpAuthenticationState.NotConfigured,
        connection = McpClientState.Failed(McpClientFailureReason.ConnectionLost),
        toolCount = 1,
        headerNames = listOf("Authorization"),
    )
    val stdio = http.copy(
        transport = McpTransportKind.Stdio,
        connection = McpClientState.Initializing,
        headerNames = emptyList(),
        description = "Example description",
        stdioEnvironmentId = "dev",
    )

    test("stdio managed state carries its destination, opaque path, and environment lifecycle") {
        val states = listOf(
            stdio,
            stdio.copy(connection = McpClientState.Failed(McpClientFailureReason.EnvironmentOffline)),
        )
        states.forEach { assertEquals(it, Json.decodeFromString<McpManagedServerState>(Json.encodeToString(it))) }
        assertFailsWith<IllegalArgumentException> { stdio.copy(stdioEnvironmentId = null) }
        assertFailsWith<IllegalArgumentException> { http.copy(stdioEnvironmentId = "dev") }
    }

    test("connection diagnostic round trips and pre-diagnostic payloads still decode") {
        val detailed: McpClientState = McpClientState.Failed(McpClientFailureReason.Transport, "Executable not found")
        assertEquals(detailed, Json.decodeFromString<McpClientState>(Json.encodeToString(detailed)))
        val legacySource = Json.encodeToString<McpClientState>(McpClientState.Failed(McpClientFailureReason.Transport))
        val legacy = JsonObject(Json.parseToJsonElement(legacySource).jsonObject - "diagnostic").toString()
        assertNull(assertIs<McpClientState.Failed>(Json.decodeFromString<McpClientState>(legacy)).diagnostic)
    }

    test("process tail retains split UTF-8 and withholds an echoed configured credential") {
        val tail = McpDiagnosticTail(maxBytes = 48)
        val secret = "fixture-secret"
        val text = ("x".repeat(100) + "\nCould not open ß: $secret").encodeToByteArray()
        val split = text.indexOf(0xc3.toByte()) + 1
        tail.append(text.copyOfRange(0, split))
        tail.append(text.copyOfRange(split, text.size))
        val rendered = checkNotNull(tail.render(listOf(secret)))
        assertTrue("x".repeat(14) in rendered, rendered)
        assertFalse("x".repeat(15) in rendered, rendered)
        assertTrue("Could not open ß:" in rendered, rendered)
        assertFalse(secret in rendered)
    }

    test("shared managed state round trips authentication and connection states") {
        val authentications = listOf(
            McpAuthenticationState.NotConfigured,
            McpAuthenticationState.LoginRequired,
            McpAuthenticationState.ReauthorizationRequired,
            McpAuthenticationState.Authorizing,
            McpAuthenticationState.Authorized,
            McpAuthenticationState.Refreshing,
            McpAuthenticationState.Failed("example failure"),
        )
        for (authentication in authentications) {
            val state = http.copy(authentication = authentication)
            assertEquals(state, Json.decodeFromString<McpManagedServerState>(Json.encodeToString(state)))
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    test("editGeneration omits null even with encodeDefaults and explicitNulls and preserves signed Long values") {
        val strictJson = Json {
            encodeDefaults = true
            explicitNulls = true
            ignoreUnknownKeys = false
        }
        for (codec in listOf(Json, strictJson)) {
            val encoded = codec.encodeToString(http)
            assertFalse("editGeneration" in codec.parseToJsonElement(encoded).jsonObject)
            assertEquals(http, codec.decodeFromString<McpManagedServerState>(encoded))
            for (generation in listOf(0L, 9_007_199_254_740_993L, -1L)) {
                val versioned = http.copy(editGeneration = generation)
                val versionedWire = codec.encodeToString(versioned)
                assertTrue("editGeneration" in codec.parseToJsonElement(versionedWire).jsonObject)
                assertEquals(versioned, codec.decodeFromString<McpManagedServerState>(versionedWire))
            }
        }
    }
}
