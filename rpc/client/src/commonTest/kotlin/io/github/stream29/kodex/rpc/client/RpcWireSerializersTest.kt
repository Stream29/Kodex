package io.github.stream29.kodex.rpc.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EnvironmentDirectoryPage
import io.github.stream29.kodex.rpc.models.EnvironmentEntriesResult
import io.github.stream29.kodex.rpc.models.EnvironmentEntryKind
import io.github.stream29.kodex.rpc.models.EnvironmentEntry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.PairSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer
import kotlin.reflect.typeOf
import kotlin.test.assertEquals
import kotlin.test.assertFalse

val rpcWireSerializersTest by testSuite {
    val originalJson = Json { encodeDefaults = true }
    test("runtime interface lookup preserves the original account usage wire bytes") {
        val json = Json { serializersModule = RpcWireSerializers; encodeDefaults = true }
        val runtime = RpcWireSerializers.serializer(typeOf<SettingsAccountUsageState>())
        for (value in listOf(
            SettingsAccountUsageState.Unavailable,
            SettingsAccountUsageState.Failed("quota exceeded"),
        )) {
            val encoded = json.encodeToString(runtime, value)
            assertEquals(originalJson.encodeToString(SettingsAccountUsageState.serializer(), value), encoded)
            assertEquals(value, json.decodeFromString(runtime, encoded))
        }
    }

    test("runtime nested collection lookup preserves original content values") {
        val json = Json { serializersModule = RpcWireSerializers }
        val runtime = RpcWireSerializers.serializer(typeOf<List<Pair<Int, ContentItem?>>>())
        val value: List<Pair<Int, ContentItem?>> = listOf(7 to ContentItem.InputText("你好"), 8 to null)
        val encoded = json.encodeToString(runtime, value)
        val staticSerializer = ListSerializer(PairSerializer(Int.serializer(), ContentItem.serializer().nullable))
        assertEquals(Json.encodeToString(staticSerializer, value), encoded)
        assertEquals(value, json.decodeFromString(runtime, encoded))
    }

    test("runtime settings wire exposes name without historical storage aliases") {
        val json = Json { serializersModule = RpcWireSerializers }
        val runtime = RpcWireSerializers.serializer(typeOf<KodexAgentSettings>())
        val settings = KodexAgentSettings(
            cwd = AgentCwd("env-test", "."),
            runner = AgentRunnerSettings.Responses(
                Recorded.Current(
                    LlmConfig.Codex(
                        providerId = "test-provider",
                        model = OpenAiModelId("fixture"),
                        effort = ReasoningEffort.Medium,
                    ),
                ),
            ),
            name = "Explicit name",
        )
        val encoded = json.encodeToJsonElement(runtime, settings).jsonObject
        assertEquals(settings.name, encoded.getValue("name").jsonPrimitive.content)
        assertFalse("autoCompactionTokenLimit" in encoded)
        val providerObj = encoded.getValue("runner").jsonObject.getValue("providerConfig").jsonObject
        assertEquals("codex", providerObj.getValue("family").jsonPrimitive.content)
        assertFalse("tier" in providerObj)
        assertEquals(settings, json.decodeFromJsonElement(runtime, encoded))
        for (oldField in listOf("threadName", "thread_name")) {
            assertFalse(oldField in encoded)
            val obsolete = JsonObject(encoded.toMutableMap().apply { put(oldField, checkNotNull(remove("name"))) })
            assertEquals("", (json.decodeFromJsonElement(runtime, obsolete) as KodexAgentSettings).name)
        }
    }

    test("backend path strings round trip without frontend path interpretation") {
        val json = Json { serializersModule = RpcWireSerializers }
        val runtime = RpcWireSerializers.serializer(typeOf<DirectoryQuery>())
        for (path in listOf("""C:\Projects\中文 space""", """\\server\share\dir""", "C:relative", "../child")) {
            val value = DirectoryQuery(path, """C:\launch""")
            val encoded = json.encodeToString(runtime, value)
            assertEquals(Json.encodeToString(DirectoryQuery.serializer(), value), encoded)
            assertEquals(value, json.decodeFromString(runtime, encoded))
        }
    }

    test("directory results preserve typed failures and ordered entries") {
        val json = Json { serializersModule = RpcWireSerializers; encodeDefaults = true }
        val listing: EnvironmentEntriesResult = EnvironmentDirectoryPage(
            """C:\launch""", """C:\""", listOf(EnvironmentEntry("child", """C:\launch\child""", EnvironmentEntryKind.Directory)),
            truncated = false, totalCount = 1,
        )
        val failed: EnvironmentEntriesResult = DirectoryValidationResult.Failure(DirectoryQueryFailure.FileSystem)
        val validation: DirectoryValidationResult =
            DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory, "/parent")
        assertEquals(listing, json.decodeFromString<EnvironmentEntriesResult>(json.encodeToString(listing)))
        assertEquals(failed, json.decodeFromString<EnvironmentEntriesResult>(json.encodeToString(failed)))
        assertEquals(validation, json.decodeFromString<DirectoryValidationResult>(json.encodeToString(validation)))
    }
}
