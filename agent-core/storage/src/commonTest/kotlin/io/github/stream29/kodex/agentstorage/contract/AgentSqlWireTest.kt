package io.github.stream29.kodex.agentstorage.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

private fun sqlFields(wire: String) = AgentSqlResultJson.parseToJsonElement(wire).jsonObject.also {
    assertEquals(JsonPrimitive(3), it["query_model_version"])
    assertEquals(JsonPrimitive("postgresql"), it["engine"])
    assertEquals(JsonPrimitive("postgresql"), it["dialect"])
}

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
        val fields = sqlFields(wire)
        assertEquals(listOf(JsonPrimitive("same"), JsonPrimitive("same")), fields.getValue("columns").jsonArray.take(2))
        val row = fields.getValue("rows").jsonArray.single().jsonArray
        assertEquals(JsonPrimitive("-9223372036854775808"), row[0].jsonObject["value"])
        assertEquals(JsonPrimitive("9223372036854775807"), row[1].jsonObject["value"])
        assertEquals(JsonPrimitive("例\n\"\\"), row[2])
        assertEquals(JsonPrimitive(false), fields["truncated"])
        assertEquals(result, AgentSqlResultJson.decodeFromString(AgentSqlQueryResult.serializer(), wire))
    }

    test("schema describes PostgreSQL types, nullability, and engine/dialect metadata") {
        val column = AgentSqlColumn("completion_status", "TEXT", true)
        val columnWire = AgentSqlResultJson.encodeToString(AgentSqlColumn.serializer(), column)
        assertEquals(JsonPrimitive("TEXT"), AgentSqlResultJson.parseToJsonElement(columnWire).jsonObject["postgres_type"])
        assertEquals(column, AgentSqlResultJson.decodeFromString(AgentSqlColumn.serializer(), columnWire))

        val schema = AgentSqlSchemaResult(
            relations = listOf(AgentSqlRelation("agents", false, listOf(column), listOf("agent_id"), emptyList())),
            functions = listOf("coalesce"),
            payloadPaths = mapOf("Work.Event.TerminalExited" to listOf("$.terminal_id")),
            examples = listOf(AgentSqlExample("Sample", "SELECT 1")),
        )
        val schemaWire = AgentSqlResultJson.encodeToString(AgentSqlSchemaResult.serializer(), schema)
        sqlFields(schemaWire)
        assertEquals(schema, AgentSqlResultJson.decodeFromString(AgentSqlSchemaResult.serializer(), schemaWire))
    }

    test("timeout has one stable diagnostic and cannot contain incomplete rows or columns") {
        val timeout = AgentSqlQueryResult(1000, error = AgentSqlDiagnostic(AgentSqlError.TIMEOUT, "Query deadline exceeded."))
        val wire = AgentSqlResultJson.encodeToString(AgentSqlQueryResult.serializer(), timeout)
        val fields = sqlFields(wire)
        assertEquals(JsonPrimitive("TIMEOUT"), fields.getValue("error").jsonObject["code"])
        for (field in listOf("rows", "columns", "truncated")) assertFalse(field in fields)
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

    test("schema failure outcome requires a structured error diagnostic") {
        val ok = AgentSqlQueryResult(1, columns = listOf("n"), rows = emptyList(), truncated = false)
        assertFailsWith<IllegalArgumentException> { AgentSqlSchemaOutcome.Failure(ok) }

        val err = AgentSqlQueryResult(7, error = AgentSqlDiagnostic(AgentSqlError.DENIED, "Outside the public read-only SQL model."))
        assertEquals(err, AgentSqlSchemaOutcome.Failure(err).result)
    }
}
