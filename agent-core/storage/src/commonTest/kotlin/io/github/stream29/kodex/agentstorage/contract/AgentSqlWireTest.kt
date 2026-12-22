package io.github.stream29.kodex.agentstorage.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val agentSqlWireTest by testSuite {
    test("canonical PostgreSQL body preserves positional duplicates and typed SQL values") {
        fun tagged(type: String, field: String, data: String) = buildJsonObject {
            put("type", type)
            put(field, data)
        }
        val result = AgentSqlQueryResult(12, listOf("same", "same", "text", "bytes", "null", "finite", "infinite"),
            listOf(listOf(
                tagged("integer", "value", Long.MIN_VALUE.toString()),
                tagged("integer", "value", Long.MAX_VALUE.toString()),
                JsonPrimitive("例\n\"\\"),
                tagged("blob", "base64", "AP8="),
                JsonNull, JsonPrimitive(1.5), tagged("real", "value", "+infinity"),
            )), truncated = false)
        val wire = AgentSqlResultJson.encodeToString(AgentSqlQueryResult.serializer(), result)
        assertTrue(wire.contains("\"query_model_version\":3"))
        assertTrue(wire.contains("\"engine\":\"postgresql\""))
        assertTrue(wire.contains("\"dialect\":\"postgresql\""))
        assertTrue(wire.contains("\"columns\":[\"same\",\"same\""))
        assertTrue(wire.contains("\"value\":\"9223372036854775807\""))
        assertTrue(wire.contains("\"value\":\"-9223372036854775808\""))
        assertTrue(wire.contains("\"例\\n\\\"\\\\\""))
        assertTrue(wire.contains("\"truncated\":false"))
        assertTrue(wire.encodeToByteArray().size > wire.length)
        assertEquals(result, AgentSqlResultJson.decodeFromString(AgentSqlQueryResult.serializer(), wire))
    }

    test("schema describes PostgreSQL types, nullability, and engine/dialect metadata") {
        val column = AgentSqlColumn("completion_status", "TEXT", true)
        val columnWire = AgentSqlResultJson.encodeToString(AgentSqlColumn.serializer(), column)
        assertTrue(columnWire.contains("\"postgres_type\":\"TEXT\""))
        assertEquals(column, AgentSqlResultJson.decodeFromString(AgentSqlColumn.serializer(), columnWire))

        val schema = AgentSqlSchemaResult(
            relations = listOf(AgentSqlRelation("agents", false, listOf(column), listOf("agent_id"), emptyList())),
            functions = listOf("coalesce"),
            payloadPaths = mapOf("Work.Event.TerminalExited" to listOf("$.terminal_id")),
            examples = listOf(AgentSqlExample("Sample", "SELECT 1")),
        )
        val schemaWire = AgentSqlResultJson.encodeToString(AgentSqlSchemaResult.serializer(), schema)
        assertTrue(schemaWire.contains("\"engine\":\"postgresql\""))
        assertTrue(schemaWire.contains("\"dialect\":\"postgresql\""))
        assertTrue(schemaWire.contains("\"query_model_version\":3"))
        assertEquals(schema, AgentSqlResultJson.decodeFromString(AgentSqlSchemaResult.serializer(), schemaWire))
    }

    test("timeout has one stable diagnostic and cannot contain incomplete rows or columns") {
        val timeout = AgentSqlQueryResult(1000, error = AgentSqlDiagnostic(AgentSqlError.TIMEOUT, "Query deadline exceeded."))
        val wire = AgentSqlResultJson.encodeToString(AgentSqlQueryResult.serializer(), timeout)
        assertTrue(wire.contains("\"code\":\"TIMEOUT\""))
        assertTrue(wire.contains("\"engine\":\"postgresql\""))
        assertTrue(wire.contains("\"dialect\":\"postgresql\""))
        assertTrue(wire.contains("\"query_model_version\":3"))
        for (field in listOf("rows", "columns", "truncated")) assertFalse(wire.contains("\"$field\""))
        assertEquals(timeout, AgentSqlResultJson.decodeFromString(AgentSqlQueryResult.serializer(), wire))
    }

    test("legacy JSON without dialect decodes with default postgresql dialect") {
        val legacyQueryWire = """{"elapsed_ms":5,"columns":["n"],"rows":[[{"type":"integer","value":"1"}]],"truncated":false,"engine":"postgresql","query_model_version":3}"""
        val decodedQuery = AgentSqlResultJson.decodeFromString(AgentSqlQueryResult.serializer(), legacyQueryWire)
        assertEquals("postgresql", decodedQuery.dialect)
        assertEquals("postgresql", decodedQuery.engine)
        assertEquals(3, decodedQuery.queryModelVersion)

        val legacyErrorWire = """{"elapsed_ms":1000,"error":{"code":"TIMEOUT","message":"Query deadline exceeded."},"engine":"postgresql","query_model_version":3}"""
        val decodedError = AgentSqlResultJson.decodeFromString(AgentSqlQueryResult.serializer(), legacyErrorWire)
        assertEquals("postgresql", decodedError.dialect)
        assertEquals(AgentSqlError.TIMEOUT, decodedError.error?.code)

        val legacySchemaWire = """{"relations":[],"functions":[],"payload_paths":{},"examples":[],"engine":"postgresql","query_model_version":3}"""
        val decodedSchema = AgentSqlResultJson.decodeFromString(AgentSqlSchemaResult.serializer(), legacySchemaWire)
        assertEquals("postgresql", decodedSchema.dialect)
        assertEquals("postgresql", decodedSchema.engine)
        assertEquals(3, decodedSchema.queryModelVersion)
    }

    test("budget fixture distinguishes exactly full from one extra encoded byte") {
        fun size(text: String) = AgentSqlResultJson.encodeToString(
            AgentSqlQueryResult.serializer(),
            AgentSqlQueryResult(1000, listOf("é", "b", "c", "d", "edge"),
                listOf(listOf(
                    JsonPrimitive("\n".repeat(140_000)), JsonPrimitive("\"".repeat(140_000)),
                    JsonPrimitive("\\".repeat(140_000)), JsonPrimitive("α".repeat(65_000)), JsonPrimitive(text),
                )), truncated = false),
        ).encodeToByteArray().size
        val boundary = "x".repeat(AgentSqlResultBytes - size(""))
        assertEquals(AgentSqlResultBytes, size(boundary))
        assertEquals(AgentSqlResultBytes + 1, size("$boundary!"))
    }

    test("schema failure outcome requires a structured error diagnostic") {
        val ok = AgentSqlQueryResult(1, columns = listOf("n"), rows = emptyList(), truncated = false)
        assertFailsWith<IllegalArgumentException> { AgentSqlSchemaOutcome.Failure(ok) }

        val err = AgentSqlQueryResult(7, error = AgentSqlDiagnostic(AgentSqlError.DENIED, "Outside the public read-only SQL model."))
        assertEquals(err, AgentSqlSchemaOutcome.Failure(err).result)
    }
}
