package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessWireException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class BusinessErrorDiagnosticsTest {
    private val secret = "fixture-credential-never-render"

    @Test
    fun wireDiagnosticsUseSchemaPathsAndSyntaxOffsetsWithoutInput() {
        val typed = assertFailsWith<BusinessWireException> {
            BusinessJson.decode(BusinessError.serializer(), """{"code":"INVALID_REQUEST","requestId":["$secret"]}""")
        }
        assertEquals("\"field_validation\"", typed.details["category"].toString())
        assertEquals("\"$.requestId\"", typed.details["field"].toString())
        assertEquals("\"kotlin.String\"", typed.details["expected"].toString())
        assertNull(typed.cause)
        assertFalse(secret in typed.toString())

        val syntax = assertFailsWith<BusinessWireException> {
            BusinessJson.decode(BusinessError.serializer(), """{"$secret":1,"$secret":2}""")
        }
        assertEquals("\"duplicate_member\"", syntax.details["category"].toString())
        assertEquals((secret.length + 6).toString(), syntax.details["offset"].toString())
        assertFalse(secret in syntax.details.toString())
    }
}
