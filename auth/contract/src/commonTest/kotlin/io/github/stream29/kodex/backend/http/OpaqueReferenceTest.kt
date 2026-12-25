package io.github.stream29.kodex.backend.http

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OpaqueReferenceTest {
    @Test
    fun referenceAndScalarGrammar() {
        assertTrue(isBusinessOpaqueReference("AAAAAAAAAAAAAAAAAAAAAA"))
        assertTrue(isBusinessOpaqueReference("_".repeat(21) + "w"))
        for (s in listOf("A".repeat(21), "A".repeat(22) + "=", "A".repeat(21) + "B", "A".repeat(20) + "/A")) {
            assertFalse(isBusinessOpaqueReference(s))
        }
    }
}
