package io.github.stream29.kodex.rpc.models

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val shellSessionStateIntentTest by testSuite {
    test("ExecCommandArguments preserves valid single-line intent name and rejects missing or invalid names on the wire") {
        val decoded = Json.decodeFromString<ExecCommandArguments>(
            """{"cmd":"pwd","yield_time_ms":10,"name":" 检查日志 🧪 "}""",
        )
        assertEquals(" 检查日志 🧪 ", decoded.name)
        assertEquals(
            decoded,
            Json.decodeFromString<ExecCommandArguments>(Json.encodeToString(ExecCommandArguments.serializer(), decoded)),
        )

        for (missingOrNullField in listOf("", ",\"name\":null")) {
            assertFailsWith<SerializationException> {
                Json.decodeFromString<ExecCommandArguments>(
                    """{"cmd":"pwd","yield_time_ms":10$missingOrNullField}""",
                )
            }
        }

        for (invalidNameField in listOf(",\"name\":\"\"", ",\"name\":\" 检查\\n日志 🧪 \"")) {
            assertFailsWith<IllegalArgumentException> {
                Json.decodeFromString<ExecCommandArguments>(
                    """{"cmd":"pwd","yield_time_ms":10$invalidNameField}""",
                )
            }
        }
    }

    test("SessionSpawnRequest and DirectoryQuery preserve optional environmentId on the wire") {
        val spawn = SessionSpawnRequest(
            launchDirectory = "/work/root",
            workingDirectory = "/work/root/sub",
            environmentId = "env-macbook-pro",
        )
        assertEquals(
            spawn,
            Json.decodeFromString<SessionSpawnRequest>(Json.encodeToString(SessionSpawnRequest.serializer(), spawn)),
        )

        val query = DirectoryQuery(
            path = "sub",
            launchBaseDirectory = "/work/root",
            environmentId = "env-xiaoxin-ubuntu",
        )
        assertEquals(
            query,
            Json.decodeFromString<DirectoryQuery>(Json.encodeToString(DirectoryQuery.serializer(), query)),
        )
    }
}
