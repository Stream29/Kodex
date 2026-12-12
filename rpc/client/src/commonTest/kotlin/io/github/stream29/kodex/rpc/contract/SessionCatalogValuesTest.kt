package io.github.stream29.kodex.rpc.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.openai.OpenAiModelId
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
    val cwd = AgentCwd("env-remote", "/work")
    val providerConfig = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("fixture"))
    val locationFields = """"cwd":{"environmentId":"env-remote","path":"/work"},"providerConfig":{"type":"responses","providerId":"test-provider","model":"fixture"}"""

    test("catalog entry preserves cwd, provider config, metadata, and sampled flags") {
        val entry = SessionCatalogEntry(
            rootAgentId = AgentId(42),
            cwd = cwd,
            providerConfig = AgentProviderConfig.Acp("client-1"),
            name = "Test session",
            createdAt = Instant.parse("2026-01-01T00:00:00Z"),
            updatedAt = Instant.parse("2026-01-02T03:04:05Z"),
            archived = true,
            running = true,
            isActive = true,
        )
        val encoded = json.encodeToJsonElement(serializer, entry)
        assertEquals(
            setOf("rootAgentId", "cwd", "providerConfig", "name", "createdAt", "updatedAt", "completionStatus", "running", "isActive"),
            encoded.jsonObject.keys,
        )
        assertEquals("Test session", encoded.jsonObject.getValue("name").jsonPrimitive.content)
        assertEquals("acp", encoded.jsonObject.getValue("providerConfig").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(entry, json.decodeFromJsonElement(serializer, encoded))
    }

    test("catalog business JSON rejects old name and sessionIndex fields") {
        for (oldField in listOf("threadName", "thread_name")) {
            assertFailsWith<SerializationException> {
                json.decodeFromString(serializer, """{"rootAgentId":42,$locationFields,"$oldField":"Old name"}""")
            }
        }
        assertFailsWith<SerializationException> {
            json.decodeFromString(serializer, """{"sessionIndex":1,"rootAgentId":42,$locationFields}""")
        }
    }

    test("active idle and running snapshots are independent of archived and default to false") {
        val defaultEntry = SessionCatalogEntry(AgentId(0), cwd, providerConfig)
        assertEquals(false, defaultEntry.running)
        assertEquals(false, defaultEntry.isActive)
        assertEquals(defaultEntry, json.decodeFromString(serializer, """{"rootAgentId":0,$locationFields}"""))
        for (archived in listOf(false, true)) {
            for ((active, running) in listOf(false to false, true to false, true to true)) {
                val entry = SessionCatalogEntry(AgentId(1), cwd, providerConfig, archived = archived, running = running, isActive = active)
                assertEquals(
                    entry,
                    json.decodeFromString(serializer, json.encodeToString(serializer, entry)),
                )
            }
        }
    }

    test("optional metadata, list order, and empty catalogs round trip") {
        val untitled = SessionCatalogEntry(AgentId(0), cwd, providerConfig)
        assertEquals(
            untitled,
            json.decodeFromString(serializer, """{"rootAgentId":0,$locationFields}"""),
        )
        val entries = listOf(SessionCatalogEntry(AgentId(8), cwd, providerConfig, "Latest"), untitled)
        val listSerializer = ListSerializer(serializer)
        assertEquals(
            entries,
            json.decodeFromString(listSerializer, json.encodeToString(listSerializer, entries)),
        )
        assertEquals(emptyList(), json.decodeFromString(listSerializer, "[]"))
    }

    test("decoding preserves existing id and title validation") {
        for (encoded in listOf(
            """{"rootAgentId":-1,$locationFields}""",
            """{"rootAgentId":1,$locationFields,"name":" "}""",
        )) {
            assertFailsWith<IllegalArgumentException> {
                json.decodeFromString(serializer, encoded)
            }
        }
    }
}
