@file:OptIn(kotlinx.rpc.internal.utils.ExperimentalRpcApi::class)

package io.github.stream29.kodex.rpc.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.kotlinxioserialization.PathAsStringSerializer
import kotlinx.io.files.Path
import kotlinx.rpc.descriptor.serviceDescriptorOf
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

val sessionCreationValuesTest by testSuite {
    test("generated GlobalRpc creation and multi-env descriptors expose required cwd and optional environmentId") {
        val descriptor = serviceDescriptorOf<GlobalRpc>()
        val creation = assertNotNull(descriptor.getCallable("createSession"))
        assertEquals(2, creation.parameters.size)
        val cwd = creation.parameters[0]
        assertEquals("cwd", cwd.name)
        assertFalse(cwd.isOptional)
        assertEquals(PathAsStringSerializer::class, cwd.type.annotations.filterIsInstance<Serializable>().single().with)
        val environmentId = creation.parameters[1]
        assertEquals("environmentId", environmentId.name)
        assertTrue(environmentId.isOptional)

        assertNotNull(descriptor.getCallable("getEnvironments"))
        assertNotNull(descriptor.getCallable("getEnvironmentsFlow"))
        assertNotNull(descriptor.getCallable("revokeEnvironment"))
        assertNotNull(descriptor.getCallable("getSessionEnvironmentId"))
    }

    test("creation path serializer round trips Unicode spaces and quoted path text as a JSON string") {
        for (cwd in listOf(Path("/fixture/项目 with spaces"), Path("relative directory/引号\"目录"))) {
            val encoded = Json.encodeToString(PathAsStringSerializer, cwd)
            assertEquals(JsonPrimitive(cwd.toString()), Json.parseToJsonElement(encoded))
            assertEquals(cwd, Json.decodeFromString(PathAsStringSerializer, encoded))
        }
    }

    test("creation path serializer rejects null and the obsolete complete settings object") {
        for (invalid in listOf("null", """{"model":"fixture-model","cwd":"/fixture"}""")) {
            assertFailsWith<SerializationException> {
                Json.decodeFromString(PathAsStringSerializer, invalid)
            }
        }
    }
}
