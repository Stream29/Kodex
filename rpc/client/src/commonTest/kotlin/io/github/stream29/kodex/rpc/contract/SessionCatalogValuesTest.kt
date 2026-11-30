package io.github.stream29.kodex.rpc.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.rpc.client.RpcWireSerializers
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

val sessionCatalogValuesTest by testSuite {
    val json = Json { serializersModule = RpcWireSerializers; encodeDefaults = true }
    val serializer = SessionCatalogEntry.serializer()

    test("catalog entry preserves metadata and sampled running and active flags") {
        val entry = SessionCatalogEntry(
            rootAgentId = AgentId(42),
            name = "Test session",
            createdAt = Instant.parse("2026-01-01T00:00:00Z"),
            updatedAt = Instant.parse("2026-01-02T03:04:05Z"),
            archived = true,
            running = true,
            isActive = true,
        )
        val encoded = json.encodeToJsonElement(serializer, entry)
        assertEquals(
            setOf("rootAgentId", "name", "createdAt", "updatedAt", "archived", "running", "isActive", "environmentId"),
            encoded.jsonObject.keys,
        )
        assertEquals("Test session", encoded.jsonObject.getValue("name").jsonPrimitive.content)
        assertEquals(entry, json.decodeFromJsonElement(serializer, encoded))
    }

    test("catalog business JSON rejects old name and sessionIndex fields") {
        for (oldField in listOf("threadName", "thread_name")) {
            assertFailsWith<SerializationException> {
                json.decodeFromString(serializer, """{"rootAgentId":42,"$oldField":"Old name"}""")
            }
        }
        assertFailsWith<SerializationException> {
            json.decodeFromString(serializer, """{"sessionIndex":1,"rootAgentId":42}""")
        }
    }

    test("active idle and running snapshots are independent of archived and default to false") {
        assertEquals(false, SessionCatalogEntry(AgentId(0)).running)
        assertEquals(false, SessionCatalogEntry(AgentId(0)).isActive)
        assertEquals(false, json.decodeFromString(serializer, """{"rootAgentId":0}""").running)
        assertEquals(false, json.decodeFromString(serializer, """{"rootAgentId":0}""").isActive)
        for (archived in listOf(false, true)) {
            for ((active, running) in listOf(false to false, true to false, true to true)) {
                val entry = SessionCatalogEntry(AgentId(1), archived = archived, running = running, isActive = active)
                assertEquals(
                    entry,
                    json.decodeFromString(serializer, json.encodeToString(serializer, entry)),
                )
            }
        }
    }

    test("uninitialized metadata list order and empty catalogs round trip") {
        val uninitialized = SessionCatalogEntry(AgentId(0))
        assertEquals(
            uninitialized,
            json.decodeFromString(serializer, """{"rootAgentId":0}"""),
        )
        val entries = listOf(SessionCatalogEntry(AgentId(8), "Latest"), uninitialized)
        val listSerializer = ListSerializer(serializer)
        assertEquals(
            entries,
            json.decodeFromString(listSerializer, json.encodeToString(listSerializer, entries)),
        )
        assertEquals(emptyList(), json.decodeFromString(listSerializer, "[]"))
    }

    test("decoding preserves existing id and title validation") {
        for (encoded in listOf(
            """{"rootAgentId":-1}""",
            """{"rootAgentId":1,"name":" "}""",
        )) {
            assertFailsWith<IllegalArgumentException> {
                json.decodeFromString(serializer, encoded)
            }
        }
    }
}
