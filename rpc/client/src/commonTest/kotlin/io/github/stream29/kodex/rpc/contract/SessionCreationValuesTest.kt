@file:OptIn(kotlinx.rpc.internal.utils.ExperimentalRpcApi::class)

package io.github.stream29.kodex.rpc.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import kotlinx.rpc.descriptor.serviceDescriptorOf
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

val sessionCreationValuesTest by testSuite {
    test("GlobalRpc uses spawnSession and no longer exposes the old environment lookup") {
        val descriptor = serviceDescriptorOf<GlobalRpc>()
        val request = assertNotNull(descriptor.getCallable("spawnSession")).parameters.single()
        assertEquals("request", request.name)
        assertFalse(request.isOptional)
        assertEquals(SessionSpawnRequest::class, request.type.kType.classifier)

        assertNotNull(descriptor.getCallable("getEnvironments"))
        assertNotNull(descriptor.getCallable("getEnvironmentsFlow"))
        assertNotNull(descriptor.getCallable("revokeEnvironment"))
        assertNull(descriptor.getCallable("createSession"))
        assertNull(descriptor.getCallable("getSessionEnvironmentId"))
    }

    test("creation preserves Unicode, spaces, and quotes in the cwd path") {
        for (path in listOf("/fixture/项目 with spaces", "relative directory/引号\"目录")) {
            val request = SessionSpawnRequest(cwd = AgentCwd("env-remote", path))
            assertEquals(request, Json.decodeFromString<SessionSpawnRequest>(Json.encodeToString(request)))
        }
    }

    test("creation allows an inherited cwd but rejects the old flat shape") {
        assertEquals(SessionSpawnRequest(), Json.decodeFromString<SessionSpawnRequest>("""{"cwd":null}"""))
        for (invalid in listOf("""{"cwd":"/fixture"}""", """{"environmentId":"env-remote"}""")) {
            assertFailsWith<SerializationException> {
                Json.decodeFromString<SessionSpawnRequest>(invalid)
            }
        }
    }
}
