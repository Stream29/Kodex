package io.github.stream29.kodex.mcp.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
                command = "example-mcp",
                environmentId = "windows-dev",
                args = listOf("--stdio"),
                environment = mapOf("MCP_TOKEN" to McpSecret("test")),
                workingDirectory = PlatformPath("""C:\Work\..\Projects"""),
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

    test("stdio settings require a non-blank environment id and preserve opaque paths") {
        val serializer = McpServerConfiguration.serializer()
        val path = """\\host\share\project"""
        val value = McpServerConfiguration.Stdio("example-mcp", "windows-dev", workingDirectory = PlatformPath(path))
        val wire = Json.encodeToJsonElement(serializer, value).jsonObject
        assertEquals(JsonPrimitive("windows-dev"), wire["environment_id"])
        assertEquals(JsonPrimitive(path), wire["working_directory"])
        val minimal = """{"type":"stdio","command":"example-mcp","environment_id":"dev"}"""
        val defaults = Json.decodeFromString<McpServerConfiguration>(minimal) as McpServerConfiguration.Stdio
        assertEquals(PlatformPath("."), defaults.workingDirectory)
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
