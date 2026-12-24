package io.github.stream29.kodex.rpc.models

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

val notificationHookModelsTest by testSuite {
    val json = Json { encodeDefaults = true }
    val hook = NotificationHook(
        name = "notify",
        types = NotificationHookType.entries.toSet(),
        command = " fixture-notifier --label '通知'\nsecond fixture ",
        environmentId = "env-local",
    )
    val frontendHook = NotificationHook(
        name = "notify",
        types = setOf(NotificationHookType.StopUnhandledError),
        command = " frontend-notifier --label '前端' ",
        environmentId = "env-local",
    )

    fun backendSettings(
        hooks: List<NotificationHook> = emptyList(),
        frontendErrorHooks: List<NotificationHook> = emptyList(),
    ) = BackendSettings(
        contextSources = AgentContextSourceSettings(),
        newSession = KodexNewSessionSettings(),
        sessionTitle = SessionTitleSettings(),
        mcpServers = emptyMap(),
        hooks = hooks,
        newLineKey = NewLineKey.ShiftEnter,
        frontendErrorHooks = frontendErrorHooks,
    )

    fun baseJsonWith(overrides: Map<String, JsonElement>): JsonObject {
        val base = json.encodeToJsonElement(BackendSettings.serializer(), backendSettings()).jsonObject
        return buildJsonObject {
            for ((k, v) in base) {
                if (k !in overrides) put(k, v)
            }
            for ((k, v) in overrides) put(k, v)
        }
    }

    test("one Hook round trips all selected notification types and the exact command") {
        val encoded = json.encodeToJsonElement(NotificationHook.serializer(), hook).jsonObject
        assertEquals(setOf("name", "types", "command", "environment_id"), encoded.keys)
        assertEquals(hook.command, encoded.getValue("command").jsonPrimitive.content)
        assertEquals(hook.environmentId, encoded.getValue("environment_id").jsonPrimitive.content)
        assertEquals(
            setOf(
                "stop_assistant_message",
                "ask_user_created",
                "stop_unhandled_error",
            ),
            encoded.getValue("types").jsonArray.map { it.jsonPrimitive.content }.toSet(),
        )
        assertEquals(hook, json.decodeFromJsonElement(NotificationHook.serializer(), encoded))
    }

    test("name whitespace is preserved verbatim through construction and JSON round trip") {
        val spaced = NotificationHook(
            name = " keep spaces ",
            types = setOf(NotificationHookType.StopAssistantMessage),
            command = " literal command ",
            environmentId = "env-1",
        )
        assertEquals(" keep spaces ", spaced.name)
        assertEquals(
            " keep spaces ",
            json.encodeToJsonElement(NotificationHook.serializer(), spaced)
                .jsonObject.getValue("name").jsonPrimitive.content,
        )
        assertEquals(spaced, json.decodeFromString<NotificationHook>(json.encodeToString(spaced)))
    }

    test("each notification type maps to its own wire value") {
        val wireByType = mapOf(
            NotificationHookType.StopAssistantMessage to "stop_assistant_message",
            NotificationHookType.AskUserCreated to "ask_user_created",
            NotificationHookType.StopUnhandledError to "stop_unhandled_error",
        )
        assertEquals(NotificationHookType.entries.toSet(), wireByType.keys)
        for ((type, wire) in wireByType) {
            assertEquals(
                wire,
                json.encodeToJsonElement(NotificationHookType.serializer(), type)
                    .jsonPrimitive.content,
            )
            assertEquals(type, json.decodeFromString<NotificationHookType>("\"$wire\""))
        }
    }

    test("backend and frontendErrorHooks preserve order in equality and stay independent") {
        val second = hook.copy(name = "also-notify")
        val secondFrontend = frontendHook.copy(name = "also-notify")
        val settings = backendSettings(
            hooks = listOf(hook, second),
            frontendErrorHooks = listOf(frontendHook, secondFrontend),
        )
        val encoded = json.encodeToString(settings)
        val decoded = json.decodeFromString<BackendSettings>(encoded)
        assertEquals(settings, decoded)
        assertEquals(listOf("notify", "also-notify"), decoded.hooks.map { it.name })
        assertEquals(listOf("notify", "also-notify"), decoded.frontendErrorHooks.map { it.name })
        assertNotEquals(settings, settings.copy(hooks = settings.hooks.reversed()))
        assertNotEquals(settings, settings.copy(frontendErrorHooks = settings.frontendErrorHooks.reversed()))
        assertEquals(
            settings,
            settings.copy(hooks = listOf(hook.copy(types = hook.types.reversed().toSet()), second)),
        )
    }

    test("missing and empty Hooks preserve BackendSettings defaults while null is rejected") {
        val base = json.encodeToJsonElement(BackendSettings.serializer(), backendSettings()).jsonObject
        val withoutHooks = JsonObject(base.filterKeys { it != "hooks" && it != "frontendErrorHooks" })
        assertEquals(backendSettings(), json.decodeFromJsonElement(BackendSettings.serializer(), withoutHooks))

        val empty = json.decodeFromJsonElement(
            BackendSettings.serializer(),
            baseJsonWith(mapOf("hooks" to JsonArray(emptyList()), "frontendErrorHooks" to JsonArray(emptyList()))),
        )
        assertTrue(empty.hooks.isEmpty())
        assertTrue(empty.frontendErrorHooks.isEmpty())
        val encodedEmpty = json.encodeToJsonElement(BackendSettings.serializer(), empty).jsonObject
        assertEquals(0, encodedEmpty.getValue("hooks").jsonArray.size)
        assertEquals(0, encodedEmpty.getValue("frontendErrorHooks").jsonArray.size)

        assertFailsWith<SerializationException> {
            json.decodeFromJsonElement(BackendSettings.serializer(), baseJsonWith(mapOf("hooks" to JsonNull)))
        }
        assertFailsWith<SerializationException> {
            json.decodeFromJsonElement(BackendSettings.serializer(), baseJsonWith(mapOf("frontendErrorHooks" to JsonNull)))
        }
    }

    test("construction and copy reject blank fields empty selections and duplicate names per scope") {
        assertFailsWith<IllegalArgumentException> { hook.copy(name = " \n\t") }
        assertFailsWith<IllegalArgumentException> { hook.copy(types = emptySet()) }
        assertFailsWith<IllegalArgumentException> { hook.copy(command = " \n\t") }
        assertFailsWith<IllegalArgumentException> { hook.copy(environmentId = " \n\t") }
        assertFailsWith<IllegalArgumentException> {
            backendSettings(hooks = listOf(hook, hook.copy(command = "other fixture")))
        }
        assertFailsWith<IllegalArgumentException> {
            backendSettings(hooks = listOf(hook)).copy(hooks = listOf(hook, hook))
        }
        assertFailsWith<IllegalArgumentException> {
            backendSettings(frontendErrorHooks = listOf(frontendHook, frontendHook.copy(command = "other fixture")))
        }
        assertFailsWith<IllegalArgumentException> {
            backendSettings(frontendErrorHooks = listOf(frontendHook)).copy(
                frontendErrorHooks = listOf(frontendHook, frontendHook),
            )
        }
        // Same name in hooks and frontendErrorHooks is allowed because namespaces are independent.
        val both = backendSettings(hooks = listOf(hook), frontendErrorHooks = listOf(frontendHook))
        assertEquals(1, both.hooks.size)
        assertEquals(1, both.frontendErrorHooks.size)
    }

    test("decoding enforces Hook validation and unique names per scope") {
        for (invalid in listOf(
            """{"name":" ","types":["stop_assistant_message"],"command":"fixture","environment_id":"env-local"}""",
            """{"name":"notify","types":[],"command":"fixture","environment_id":"env-local"}""",
            """{"name":"notify","types":["stop_assistant_message"],"command":" ","environment_id":"env-local"}""",
            """{"name":"notify","types":["stop_assistant_message"],"command":"fixture","environment_id":" "}""",
        )) {
            assertFailsWith<IllegalArgumentException> {
                json.decodeFromString<NotificationHook>(invalid)
            }
        }
        val encodedHook = json.encodeToJsonElement(NotificationHook.serializer(), hook)
        val encodedFrontendHook = json.encodeToJsonElement(NotificationHook.serializer(), frontendHook)
        assertFailsWith<IllegalArgumentException> {
            json.decodeFromJsonElement(
                BackendSettings.serializer(),
                baseJsonWith(mapOf("hooks" to JsonArray(listOf(encodedHook, encodedHook)))),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            json.decodeFromJsonElement(
                BackendSettings.serializer(),
                baseJsonWith(mapOf("frontendErrorHooks" to JsonArray(listOf(encodedFrontendHook, encodedFrontendHook)))),
            )
        }
    }

    test("required fields unknown types and the old single type shape are rejected") {
        for (invalid in listOf(
            """{"types":["stop_assistant_message"],"command":"fixture","environment_id":"env-local"}""",
            """{"name":"notify","command":"fixture","environment_id":"env-local"}""",
            """{"name":"notify","types":["stop_assistant_message"],"environment_id":"env-local"}""",
            """{"name":"notify","types":["stop_assistant_message"],"command":"fixture"}""",
            """{"name":null,"types":["stop_assistant_message"],"command":"fixture","environment_id":"env-local"}""",
            """{"name":"notify","types":null,"command":"fixture","environment_id":"env-local"}""",
            """{"name":"notify","types":["stop_assistant_message"],"command":null,"environment_id":"env-local"}""",
            """{"name":"notify","types":["stop_assistant_message"],"command":"fixture","environment_id":null}""",
            """{"name":"notify","types":["future_notification"],"command":"fixture","environment_id":"env-local"}""",
            """{"name":"notify","types":[null],"command":"fixture","environment_id":"env-local"}""",
            """{"name":"notify","type":"stop_assistant_message","command":"fixture","environment_id":"env-local"}""",
        )) {
            assertFailsWith<SerializationException> {
                json.decodeFromString<NotificationHook>(invalid)
            }
        }
    }

    test("duplicate type selections decode as one selection") {
        val decoded = json.decodeFromString<NotificationHook>(
            """{"name":"notify","types":["stop_assistant_message","stop_assistant_message"],"command":"fixture","environment_id":"env-local"}""",
        )
        assertEquals(setOf(NotificationHookType.StopAssistantMessage), decoded.types)
        assertEquals(
            1,
            json.encodeToJsonElement(NotificationHook.serializer(), decoded)
                .jsonObject.getValue("types").jsonArray.size,
        )
    }
}
