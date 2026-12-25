package io.github.stream29.kodex.rpc.models

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val shellSessionStateIntentTest by testSuite {
    test("SpawnTerminalArguments preserves valid single-line intent name and rejects missing or invalid names on the wire") {
        val decoded = Json.decodeFromString<SpawnTerminalArguments>(
            """{"cmd":"pwd","timeout":10,"name":" 检查日志 🧪 "}""",
        )
        assertEquals(" 检查日志 🧪 ", decoded.name)
        assertEquals(
            decoded,
            Json.decodeFromString<SpawnTerminalArguments>(Json.encodeToString(SpawnTerminalArguments.serializer(), decoded)),
        )

        for (missingOrNullField in listOf("", ",\"name\":null")) {
            assertFailsWith<SerializationException> {
                Json.decodeFromString<SpawnTerminalArguments>(
                    """{"cmd":"pwd","timeout":10$missingOrNullField}""",
                )
            }
        }

        for (invalidNameField in listOf(",\"name\":\"\"", ",\"name\":\" 检查\\n日志 🧪 \"")) {
            assertFailsWith<IllegalArgumentException> {
                Json.decodeFromString<SpawnTerminalArguments>(
                    """{"cmd":"pwd","timeout":10$invalidNameField}""",
                )
            }
        }
    }

    test("SessionSpawnRequest preserves cwd and provider overrides; DirectoryQuery contains only paths") {
        val spawn = SessionSpawnRequest(
            cwd = AgentCwd("env-macbook-pro", "/work/root/sub"),
            providerConfig = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("fixture")).toSelection(),
        )
        val encoded = Json.encodeToString(SessionSpawnRequest.serializer(), spawn)
        assertEquals(
            Json.parseToJsonElement(
                """{"cwd":{"environmentId":"env-macbook-pro","path":"/work/root/sub"},"providerConfig":{"type":"responses","providerId":"test-provider","model":"fixture"}}""",
            ),
            Json.parseToJsonElement(encoded),
        )
        assertEquals(spawn, Json.decodeFromString<SessionSpawnRequest>(encoded))

        val query = DirectoryQuery(
            path = "sub",
            launchBaseDirectory = "/work/root",
        )
        val queryEncoded = Json.encodeToString(DirectoryQuery.serializer(), query)
        assertEquals(
            Json.parseToJsonElement("""{"path":"sub","launchBaseDirectory":"/work/root"}"""),
            Json.parseToJsonElement(queryEncoded),
        )
        assertEquals(query, Json.decodeFromString<DirectoryQuery>(queryEncoded))
    }
}
