package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessWireException
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BusinessErrorDiagnosticsTest {
    private val secret = "fixture-credential-never-render"

    @Test
    fun wireDiagnosticsUseSchemaPathsAndSyntaxOffsetsWithoutInput() {
        val typed = assertFailsWith<BusinessWireException> {
            BusinessJson.decode(BusinessError.serializer(), """{"code":"INVALID_REQUEST","requestId":["$secret"]}""")
        }
        assertEquals(JsonPrimitive("field_validation"), typed.details["category"])
        assertEquals(JsonPrimitive("$.requestId"), typed.details["field"])
        val expected = assertIs<JsonPrimitive>(typed.details["expected"])
        assertTrue(expected.isString)
        assertTrue(expected.content.isNotBlank())
        assertFalse(secret in expected.content)
        assertNull(typed.cause)
        assertFalse(secret in typed.toString())

        val syntax = assertFailsWith<BusinessWireException> {
            BusinessJson.decode(BusinessError.serializer(), """{"$secret":1,"$secret":2}""")
        }
        assertEquals(JsonPrimitive("duplicate_member"), syntax.details["category"])
        assertEquals(JsonPrimitive(secret.length + 6), syntax.details["offset"])
        assertFalse(secret in syntax.details.toString())
    }
}
