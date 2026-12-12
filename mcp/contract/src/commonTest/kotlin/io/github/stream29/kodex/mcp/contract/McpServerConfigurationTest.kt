package io.github.stream29.kodex.mcp.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val mcpServerConfigurationTest by testSuite {
    test("round trips every transport through its public serializer") {
        val configurations = listOf(
            McpServerConfiguration.StreamableHttp(
                url = "https://example.test/mcp",
                headers = mapOf("Authorization" to McpSecret("Bearer test")),
                enabled = false,
                description = "Remote docs",
            ),
            McpServerConfiguration.StreamableHttp(
                url = "https://dynamic.example.test/mcp",
                oauth = McpOAuthConfiguration.Uninitialized(
                    client = McpOAuthClient(),
                ),
            ),
            McpServerConfiguration.Stdio(
                command = """Set-Location -LiteralPath 'C:\Work\..\Projects'; example-mcp --stdio""",
                environmentId = "windows-dev",
                description = "Local docs",
            ),
        )

        configurations.forEach { configuration ->
            val encoded = Json.encodeToString<McpServerConfiguration>(configuration)

            assertTrue(encoded.contains("\"type\""))
            assertEquals(
                configuration,
                Json.decodeFromString<McpServerConfiguration>(encoded),
            )
        }
    }

    test("stdio settings serialize the command unchanged and render the executable without secret values") {
        val serializer = McpServerConfiguration.serializer()
        val command = """ ${'$'}env:MCP_TOKEN='fixture-secret'; & '\\host\share\example mcp.exe' --stdio """
        val value = McpServerConfiguration.Stdio(command, "windows-dev")
        val wire = Json.encodeToJsonElement(serializer, value).jsonObject
        assertEquals(setOf("type", "environment_id", "command"), wire.keys)
        assertEquals(JsonPrimitive("windows-dev"), wire["environment_id"])
        assertEquals(JsonPrimitive(command), wire["command"])
        assertEquals(value, Json.decodeFromJsonElement(serializer, wire))
        assertFalse("fixture-secret" in value.toString())
        assertFalse("fixture-secret" in McpStdioDraft(command, "windows-dev").toString())
        assertTrue("example mcp.exe" in value.toString())
        assertTrue("example mcp.exe" in McpStdioDraft(command, "windows-dev").toString())
        for (separator in listOf('\r', '\n', '\u0000')) {
            val failure = assertFailsWith<IllegalArgumentException> { value.copy(command = "$command${separator}extra") }
            assertFalse("fixture-secret" in failure.toString())
        }
        val minimal = """{"type":"stdio","command":"example-mcp","environment_id":"dev"}"""
        val defaults = Json.decodeFromString<McpServerConfiguration>(minimal) as McpServerConfiguration.Stdio
        assertEquals(true, defaults.enabled)
        assertEquals("", defaults.description)
        assertFailsWith<SerializationException> {
            Json.decodeFromString<McpServerConfiguration>("""{"type":"stdio","command":"example-mcp"}""")
        }
        assertFailsWith<IllegalArgumentException> {
            Json.decodeFromString<McpServerConfiguration>(minimal.replace("\"dev\"", "\" \""))
        }
    }

    test("draft conversion preserves configured descriptions and the stdio destination") {
        val stdio = McpServerDraft.Stdio(
            "docs", configuration = McpStdioDraft("example-mcp", "dev"), description = "Stdio docs",
        )
        assertEquals(
            McpServerConfiguration.Stdio("example-mcp", "dev", description = "Stdio docs"),
            stdio.toConfiguration(null, false),
        )
        val http = McpServerDraft.StreamableHttp(
            "docs", configuration = McpStreamableHttpDraft("https://example.test"), description = "HTTP docs",
        )
        assertEquals(
            McpServerConfiguration.StreamableHttp("https://example.test", description = "HTTP docs"),
            http.toConfiguration(null, false),
        )
    }

    test("redacts every sensitive value from diagnostics") {
        val configuration = McpServerConfiguration.StreamableHttp(
            url = "https://example.test/mcp",
            headers = mapOf("Authorization" to McpSecret("Bearer private")),
            oauth = McpOAuthConfiguration.Initialized(
                client = McpOAuthClient(
                    clientId = "client",
                    clientSecret = McpSecret("client-private"),
                ),
                resolvedAuthorizationEndpoint = "https://example.test/authorize",
                resolvedTokenEndpoint = "https://example.test/token",
                accessToken = McpSecret("access-private"),
                refreshToken = McpSecret("refresh-private"),
            ),
        )

        val diagnostic = configuration.toString()

        assertTrue("Bearer private" !in diagnostic, diagnostic)
        assertTrue("client-private" !in diagnostic, diagnostic)
        assertTrue("access-private" !in diagnostic, diagnostic)
        assertTrue("refresh-private" !in diagnostic, diagnostic)
        assertTrue("<redacted>" in diagnostic, diagnostic)
    }

    test("validatedName rejects blank and reserved CLI domain names while allowing punctuation") {
        assertTrue("config" in ReservedMcpServerNames)
        assertTrue("daemon" in ReservedMcpServerNames)
        assertTrue("environment" in ReservedMcpServerNames)
        assertTrue("shell" in ReservedMcpServerNames)
        assertTrue("acp" in ReservedMcpServerNames)
        assertTrue("event" in ReservedMcpServerNames)
        ReservedMcpServerNames.forEach { reserved ->
            assertFailsWith<IllegalArgumentException> {
                McpServerDraft.Stdio(
                    serverName = " $reserved ",
                    configuration = McpStdioDraft(command = "example-mcp", environmentId = "dev"),
                ).validatedName()
            }
        }
        assertEquals(
            "a-b",
            McpServerDraft.Stdio(
                serverName = " a-b ",
                configuration = McpStdioDraft(command = "example-mcp", environmentId = "dev"),
            ).validatedName(),
        )
        assertEquals(
            "a_b",
            McpServerDraft.Stdio(
                serverName = "a_b",
                configuration = McpStdioDraft(command = "example-mcp", environmentId = "dev"),
            ).validatedName(),
        )
    }
}
