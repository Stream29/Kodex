package io.github.stream29.kodex.rpc.models

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

val oauthModelsTest by testSuite {
    val json = Json

    test("typed targets round trip OpenAI create/relogin targets and an exact MCP server name") {
        for (inner in listOf(
            OpenAiOAuthTarget.CreateNew(),
            OpenAiOAuthTarget.CreateNew("work"),
            OpenAiOAuthTarget.Relogin("cred-1"),
        )) {
            val target = OAuthTarget.OpenAi(inner)
            val encoded = json.encodeToJsonElement(OAuthTarget.serializer(), target)
            assertEquals("openai", encoded.jsonObject.getValue("type").jsonPrimitive.content)
            assertEquals(target, json.decodeFromJsonElement(OAuthTarget.serializer(), encoded))
        }
        val defaultOpenAi = json.decodeFromString(OAuthTarget.serializer(), """{"type":"openai"}""")
        assertEquals(OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew()), defaultOpenAi)

        val target = OAuthTarget.Mcp("My MCP server")
        val encoded = json.encodeToJsonElement(OAuthTarget.serializer(), target)
        assertEquals(setOf("type", "serverName"), encoded.jsonObject.keys)
        assertEquals("mcp", encoded.jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(target, json.decodeFromJsonElement(OAuthTarget.serializer(), encoded))
    }

    test("target decoding rejects invalid and unknown destinations") {
        for (encoded in listOf(
            """{"type":"openai","target":{"type":"create_new","label":" "}}""",
            """{"type":"openai","target":{"type":"relogin","credentialId":" "}}""",
            """{"type":"mcp","serverName":" "}""",
            """{"type":"unknown","serverName":"test"}""",
        )) {
            assertFailsWith<IllegalArgumentException> {
                json.decodeFromString(OAuthTarget.serializer(), encoded)
            }
        }
    }

    test("authorization round trips challenge variants without leaking secrets in toString") {
        val browser = OAuthAuthorization(
            attemptId = 42L,
            challenge = OAuthChallenge.BrowserRedirect(
                url = "https://example.invalid/authorize?state=test-state&redirect_uri=" +
                    "http%3A%2F%2F127.0.0.1%3A8765%2Fcallback",
            ),
        )
        val encoded = json.encodeToJsonElement(OAuthAuthorization.serializer(), browser)
        assertEquals(setOf("attemptId", "challenge"), encoded.jsonObject.keys)
        assertEquals(browser, json.decodeFromJsonElement(OAuthAuthorization.serializer(), encoded))
        assertFalse(browser.toString().contains("test-state"))

        val device = OAuthAuthorization(
            attemptId = 43L,
            challenge = OAuthChallenge.DeviceCode("https://auth.openai.com/codex/device", "ABCD-1234"),
        )
        val deviceEncoded = json.encodeToJsonElement(OAuthAuthorization.serializer(), device)
        assertEquals(device, json.decodeFromJsonElement(OAuthAuthorization.serializer(), deviceEncoded))
        assertFalse(device.toString().contains("ABCD-1234"))
    }

    test("authorization decoding preserves positive id and nonblank challenge requirements") {
        for (encoded in listOf(
            """{"attemptId":0,"challenge":{"type":"browser_redirect","url":"https://example.invalid/authorize"}}""",
            """{"attemptId":-1,"challenge":{"type":"browser_redirect","url":"https://example.invalid/authorize"}}""",
            """{"attemptId":1,"challenge":{"type":"browser_redirect","url":" "}}""",
            """{"attemptId":1,"challenge":{"type":"device_code","verificationUrl":"https://auth.openai.com/codex/device","userCode":" "}}""",
        )) {
            assertFailsWith<IllegalArgumentException> {
                json.decodeFromString(OAuthAuthorization.serializer(), encoded)
            }
        }
    }

    test("operation events have stable tags and committed carries no URL or credential") {
        val authorization = OAuthAuthorization(42, OAuthChallenge.BrowserRedirect("https://example.invalid/?state=transient"))
        val prepared = OAuthLoginEvent.Authorization(authorization)
        val codec = OAuthLoginEvent.serializer()
        val record = json.encodeToJsonElement(codec, prepared).jsonObject
        assertEquals("authorization", record.getValue("type").jsonPrimitive.content)
        assertEquals(prepared, json.decodeFromJsonElement(codec, record))
        assertFalse(prepared.toString().contains("transient"))
        val committed = json.encodeToJsonElement(codec, OAuthLoginEvent.Committed).jsonObject
        assertEquals(setOf("type"), committed.keys)
        assertEquals("committed", committed.getValue("type").jsonPrimitive.content)
    }

    test("McpOAuthRedirectUri round trips redirect_uri and rejects blank values") {
        val value = McpOAuthRedirectUri("https://kodex.example.test/sub/oauth/mcp/callback")
        val encoded = json.encodeToJsonElement(McpOAuthRedirectUri.serializer(), value)
        assertEquals(setOf("redirect_uri"), encoded.jsonObject.keys)
        assertEquals(value.redirectUri, encoded.jsonObject.getValue("redirect_uri").jsonPrimitive.content)
        assertEquals(value, json.decodeFromJsonElement(McpOAuthRedirectUri.serializer(), encoded))

        for (bad in listOf("", "   ")) {
            assertFailsWith<IllegalArgumentException> { McpOAuthRedirectUri(bad) }
            assertFailsWith<IllegalArgumentException> {
                json.decodeFromString(McpOAuthRedirectUri.serializer(), """{"redirect_uri":"$bad"}""")
            }
        }
    }
}
