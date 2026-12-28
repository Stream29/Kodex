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

    test("stdio settings serialize the command unchanged without leaking secret values") {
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
    }

    test("isMountableMcpServerName and resolveMcpServerName enforce mountability and raw original-key preservation") {
        assertTrue(ReservedMcpServerNames.isNotEmpty())
        assertTrue("shell" in ReservedMcpServerNames)
        assertTrue("terminal" in ReservedMcpServerNames)

        for (invalid in listOf("", "   ", "\t\n", "-", "-demo", "\u0000", "a\u0000b")) {
            assertFalse(isMountableMcpServerName(invalid), "Expected unmountable: ${invalid.encodeToByteArray().toList()}")
            assertFailsWith<IllegalArgumentException> {
                resolveMcpServerName(invalid)
            }
        }
        ReservedMcpServerNames.forEach { reserved ->
            assertFalse(isMountableMcpServerName(reserved))
            assertTrue(isMountableMcpServerName(" $reserved "))
            assertTrue(isMountableMcpServerName(reserved.uppercase()))
            assertFailsWith<IllegalArgumentException> {
                resolveMcpServerName(" $reserved ")
            }
            assertFailsWith<IllegalArgumentException> {
                McpServerDraft.Stdio(
                    serverName = " $reserved ",
                    configuration = McpStdioDraft(command = "example-mcp", environmentId = "dev"),
                ).validatedName()
            }
            // Preserving an exact captured legacy key bypasses new-name admission.
            assertEquals(reserved, resolveMcpServerName(reserved, originalName = reserved))
            // Renaming away from a reserved legacy key succeeds; renaming to one is rejected.
            assertEquals("renamed", resolveMcpServerName("renamed", originalName = reserved))
            assertFailsWith<IllegalArgumentException> {
                resolveMcpServerName(reserved, originalName = "foo")
            }
        }

        val mountableSpecial = listOf("a-b", "a_b", "@a=b", "+a=b", "/a=b", "a=b", "agent list", "文档", " foo ", " -demo", "a\tb", "a\nb")
        for (name in mountableSpecial) {
            assertTrue(isMountableMcpServerName(name), "Expected mountable: '$name'")
        }
        for (name in listOf("a-b", "a_b", "@a=b", "+a=b", "/a=b", "a=b", "agent list", "文档", "a\tb", "a\nb")) {
            assertEquals(name, resolveMcpServerName(name))
            assertEquals(
                name,
                McpServerDraft.Stdio(
                    serverName = name,
                    configuration = McpStdioDraft(command = "example-mcp", environmentId = "dev"),
                ).validatedName(),
            )
        }
        assertEquals("a-b", resolveMcpServerName(" a-b "))
        assertEquals(
            "a-b",
            McpServerDraft.Stdio(
                serverName = " a-b ",
                configuration = McpStdioDraft(command = "example-mcp", environmentId = "dev"),
            ).validatedName(),
        )

        // Exact captured legacy keys stay unchanged; any edit goes through the new-name rule.
        for (legacy in listOf(" foo ", "-demo", "a\u0000b", " config ")) {
            assertEquals(legacy, resolveMcpServerName(legacy, originalName = legacy))
        }
        assertEquals("foo", resolveMcpServerName("foo", originalName = " foo "))
        assertEquals("foo", resolveMcpServerName(" foo  ", originalName = " foo "))
        assertEquals("foo", resolveMcpServerName(" foo ", originalName = "foo"))
        assertFailsWith<IllegalArgumentException> { resolveMcpServerName(" -demo ", originalName = "foo") }
        assertFailsWith<IllegalArgumentException> { resolveMcpServerName("config", originalName = " config ") }
        assertFailsWith<IllegalArgumentException> { resolveMcpServerName("a\u0000b ", originalName = "a\u0000b") }
    }

    test("legacy OAuth client JSON without redirect_uri retains DefaultMcpOAuthRedirectUri") {
        val legacyJson = """{"type":"streamable_http","url":"https://example.test/mcp","oauth":{"type":"uninitialized","client":{}}}"""
        val decoded = Json.decodeFromString<McpServerConfiguration>(legacyJson) as McpServerConfiguration.StreamableHttp
        assertEquals(DefaultMcpOAuthRedirectUri, decoded.oauth?.client?.redirectUri)
    }

    test("loginIdentity and invalidatedMcpOAuthServerNames uphold identity, preservation, and redaction invariants") {
        val baseClient = McpOAuthClient(
            clientId = "cid",
            clientSecret = McpSecret("client-secret-plain"),
            redirectUri = "https://kodex.example.test/oauth/mcp/callback",
            authorizationEndpoint = "https://auth.example.test/authorize",
            tokenEndpoint = "https://auth.example.test/token",
        )
        val baseOAuth = McpOAuthConfiguration.Initialized(
            client = baseClient,
            resource = "https://mcp.example.test/mcp",
            scopes = listOf("read", "write"),
            resolvedAuthorizationEndpoint = "https://auth.example.test/authorize",
            resolvedTokenEndpoint = "https://auth.example.test/token",
            tokenEndpointAuthMethod = McpOAuthTokenEndpointAuthMethod.ClientSecretPost,
            accessToken = McpSecret("access-1"),
            refreshToken = McpSecret("refresh-1"),
            expiresAtEpochSeconds = 1_000L,
        )
        val baseServer = McpServerConfiguration.StreamableHttp(
            url = "https://mcp.example.test/mcp",
            headers = mapOf("X-Api" to McpSecret("h1")),
            oauth = baseOAuth,
            enabled = true,
            description = "initial",
        )
        val plainHttp = McpServerConfiguration.StreamableHttp(url = "https://plain.example.test/mcp")
        val stdioServer = McpServerConfiguration.Stdio(command = "example-mcp", environmentId = "dev")

        assertFalse("client-secret-plain" in baseOAuth.loginIdentity().toString())

        val before = mapOf("srv" to baseServer, "plain" to plainHttp, "stdio" to stdioServer)
        // Reflexivity
        assertEquals(emptySet(), invalidatedMcpOAuthServerNames(before, before))

        // Preservation truth table
        val preservedVariants = listOf(
            before + ("srv" to baseServer.copy(enabled = false)),
            before + ("srv" to baseServer.copy(description = "updated")),
            before + ("srv" to baseServer.copy(headers = mapOf("X-Api" to McpSecret("h2")))),
            before + ("added" to baseServer),
            before + ("plain" to plainHttp.copy(oauth = McpOAuthConfiguration.Uninitialized(baseClient))),
            before + (
                "srv" to baseServer.copy(
                    oauth = baseOAuth.copy(
                        resolvedAuthorizationEndpoint = "https://auth2.example.test/authorize",
                        resolvedTokenEndpoint = "https://auth2.example.test/token",
                        tokenEndpointAuthMethod = McpOAuthTokenEndpointAuthMethod.ClientSecretBasic,
                        accessToken = McpSecret("access-2"),
                        refreshToken = McpSecret("refresh-2"),
                        expiresAtEpochSeconds = 2_000L,
                    ),
                )
            ),
            before + (
                "srv" to baseServer.copy(
                    oauth = McpOAuthConfiguration.Uninitialized(
                        client = baseClient,
                        resource = baseOAuth.resource,
                        scopes = baseOAuth.scopes,
                    ),
                )
            ),
        )
        for (after in preservedVariants) {
            assertEquals(emptySet(), invalidatedMcpOAuthServerNames(before, after))
        }

        // Invalidation truth table
        val invalidatedVariants = listOf(
            before - "srv", // deleted
            (before - "srv") + ("srv-renamed" to baseServer), // renamed: only old name invalidated
            before + ("srv" to stdioServer), // switched to Stdio
            before + ("srv" to baseServer.copy(oauth = null)), // oauth removed
            before + ("srv" to baseServer.copy(url = "https://other.example.test/mcp")), // url changed
            before + ("srv" to baseServer.copy(oauth = baseOAuth.copy(client = baseClient.copy(clientId = "cid-2")))),
            before + ("srv" to baseServer.copy(oauth = baseOAuth.copy(client = baseClient.copy(clientSecret = McpSecret("other"))))),
            before + ("srv" to baseServer.copy(oauth = baseOAuth.copy(client = baseClient.copy(redirectUri = "https://other.test/cb")))),
            before + ("srv" to baseServer.copy(oauth = baseOAuth.copy(client = baseClient.copy(authorizationEndpoint = "https://other/auth")))),
            before + ("srv" to baseServer.copy(oauth = baseOAuth.copy(client = baseClient.copy(tokenEndpoint = "https://other/token")))),
            before + ("srv" to baseServer.copy(oauth = baseOAuth.copy(resource = "https://other.example.test/mcp"))),
            before + ("srv" to baseServer.copy(oauth = baseOAuth.copy(scopes = listOf("read")))),
        )
        for (after in invalidatedVariants) {
            val result = invalidatedMcpOAuthServerNames(before, after)
            assertEquals(setOf("srv"), result)
            // Subset invariant: result only contains names that had StreamableHttp + oauth in before
            assertTrue(result.all { name -> (before[name] as? McpServerConfiguration.StreamableHttp)?.oauth != null })
        }
    }
}
