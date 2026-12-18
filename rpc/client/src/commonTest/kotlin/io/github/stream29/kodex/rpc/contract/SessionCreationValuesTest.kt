package io.github.stream29.kodex.rpc.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val sessionCreationValuesTest by testSuite {
    test("creation preserves Unicode, spaces, and quotes in the cwd path") {
        for (path in listOf("/fixture/项目 with spaces", "relative directory/引号\"目录")) {
            val request = SessionSpawnRequest(cwd = AgentCwd("env-remote", path))
            assertEquals(request, Json.decodeFromString<SessionSpawnRequest>(Json.encodeToString(request)))
        }
    }

    test("creation allows an inherited cwd but rejects the old flat shape") {
        assertEquals("{}", Json.encodeToString(SessionSpawnRequest()))
        assertEquals(SessionSpawnRequest(name = "项目"), Json.decodeFromString<SessionSpawnRequest>("""{"name":"项目"}"""))
        assertEquals(SessionSpawnRequest(), Json.decodeFromString<SessionSpawnRequest>("""{"cwd":null}"""))
        for (invalid in listOf("""{"cwd":"/fixture"}""", """{"environmentId":"env-remote"}""")) {
            assertFailsWith<SerializationException> {
                Json.decodeFromString<SessionSpawnRequest>(invalid)
            }
        }
    }
}
