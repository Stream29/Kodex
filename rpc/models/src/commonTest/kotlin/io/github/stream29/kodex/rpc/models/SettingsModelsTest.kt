package io.github.stream29.kodex.rpc.models

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.mcp.contract.McpOAuthClient
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration
import io.github.stream29.kodex.mcp.contract.McpSecret
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

val settingsModelsTest by testSuite {
    val json = Json { encodeDefaults = true }

    fun minimalBackendSettings(
        hooks: List<NotificationHook> = emptyList(),
        newLineKey: NewLineKey = NewLineKey.ShiftEnter,
        frontendErrorHooks: List<NotificationHook> = emptyList(),
    ) = BackendSettings(
        contextSources = AgentContextSourceSettings(),
        newSession = KodexNewSessionSettings(),
        sessionTitle = SessionTitleSettings(),
        mcpServers = emptyMap(),
        hooks = hooks,
        newLineKey = newLineKey,
        frontendErrorHooks = frontendErrorHooks,
    )

    test("backend settings round trip complete MCP credentials, newLineKey, and both hook lists") {
        val backendHook = NotificationHook(
            name = "notify",
            types = setOf(NotificationHookType.StopAssistantMessage, NotificationHookType.StopUnhandledError),
            command = "notify-backend",
            environmentId = "env-remote",
        )
        val frontendHook = NotificationHook(
            name = "notify",
            types = setOf(NotificationHookType.StopUnhandledError),
            command = "notify-frontend",
            environmentId = "env-remote",
        )
        val settings = BackendSettings(
            contextSources = AgentContextSourceSettings(
                customSources = listOf(AgentContextCustomSource("/test/context")),
            ),
            newSession = KodexNewSessionSettings(
                defaultEnvironmentId = "env-remote",
                providerConfig = AgentProviderConfig.Acp("client-1"),
            ),
            sessionTitle = SessionTitleSettings(),
            mcpServers = mapOf(
                "test-http" to McpServerConfiguration.StreamableHttp(
                    url = "https://example.invalid/mcp",
                    headers = mapOf("Authorization" to McpSecret("test-header-secret")),
                    oauth = McpOAuthConfiguration.Initialized(
                        client = McpOAuthClient(
                            clientId = "test-client",
                            clientSecret = McpSecret("test-client-secret"),
                        ),
                        resolvedAuthorizationEndpoint = "https://example.invalid/authorize",
                        resolvedTokenEndpoint = "https://example.invalid/token",
                        accessToken = McpSecret("test-access-token"),
                        refreshToken = McpSecret("test-refresh-token"),
                    ),
                ),
                "test-stdio" to McpServerConfiguration.Stdio(
                    command = "cd '/test/mcp' && TEST_TOKEN='test-environment-secret' test-command",
                    environmentId = "test-environment",
                    description = "Stdio server",
                ),
            ),
            hooks = listOf(backendHook),
            newLineKey = NewLineKey.Enter,
            frontendErrorHooks = listOf(frontendHook),
        )
        val encoded = json.encodeToJsonElement(BackendSettings.serializer(), settings)
        assertEquals(
            setOf(
                "toolRouting",
                "contextSources",
                "newSession",
                "sessionTitle",
                "mcpServers",
                "hooks",
                "newLineKey",
                "frontendErrorHooks",
            ),
            encoded.jsonObject.keys,
        )
        for (secret in listOf(
            "test-header-secret",
            "test-client-secret",
            "test-access-token",
            "test-refresh-token",
            "test-environment-secret",
        )) {
            assertTrue(secret in encoded.toString())
        }
        assertEquals(settings, json.decodeFromJsonElement(BackendSettings.serializer(), encoded))
    }

    test("backend settings require an explicit complete initial snapshot") {
        assertFailsWith<SerializationException> {
            json.decodeFromString(BackendSettings.serializer(), "{}")
        }
    }

    test("backend settings decode legacy snapshot omitting newLineKey and frontendErrorHooks with defaults") {
        val fullObject = json.encodeToJsonElement(BackendSettings.serializer(), minimalBackendSettings()).jsonObject
        val legacyObject = JsonObject(fullObject.filterKeys { it != "newLineKey" && it != "frontendErrorHooks" && it != "hooks" })
        val decoded = json.decodeFromJsonElement(BackendSettings.serializer(), legacyObject)
        assertEquals(NewLineKey.ShiftEnter, decoded.newLineKey)
        assertTrue(decoded.hooks.isEmpty())
        assertTrue(decoded.frontendErrorHooks.isEmpty())
    }

    test("backend settings validate hooks and frontendErrorHooks name uniqueness independently") {
        val backendHook = NotificationHook(
            name = "shared-name",
            types = setOf(NotificationHookType.StopAssistantMessage),
            command = "echo backend",
            environmentId = "env-1",
        )
        val frontendHook = NotificationHook(
            name = "shared-name",
            types = setOf(NotificationHookType.StopUnhandledError),
            command = "echo frontend",
            environmentId = "env-1",
        )
        val allowed = minimalBackendSettings(
            hooks = listOf(backendHook),
            frontendErrorHooks = listOf(frontendHook),
        )
        assertEquals(listOf(backendHook), allowed.hooks)
        assertEquals(listOf(frontendHook), allowed.frontendErrorHooks)

        assertFailsWith<IllegalArgumentException> {
            minimalBackendSettings(hooks = listOf(backendHook, backendHook.copy(command = "echo other")))
        }
        assertFailsWith<IllegalArgumentException> {
            minimalBackendSettings(frontendErrorHooks = listOf(frontendHook, frontendHook.copy(command = "echo other")))
        }
    }

    test("backend settings reject null newLineKey and null frontendErrorHooks") {
        val base = json.encodeToJsonElement(BackendSettings.serializer(), minimalBackendSettings()).jsonObject
        val withNullNewLineKey = buildJsonObject {
            for ((k, v) in base) put(k, if (k == "newLineKey") kotlinx.serialization.json.JsonNull else v)
        }
        val withNullFrontendHooks = buildJsonObject {
            for ((k, v) in base) put(k, if (k == "frontendErrorHooks") kotlinx.serialization.json.JsonNull else v)
        }
        assertFailsWith<SerializationException> {
            json.decodeFromJsonElement(BackendSettings.serializer(), withNullNewLineKey)
        }
        assertFailsWith<SerializationException> {
            json.decodeFromJsonElement(BackendSettings.serializer(), withNullFrontendHooks)
        }
    }
}
