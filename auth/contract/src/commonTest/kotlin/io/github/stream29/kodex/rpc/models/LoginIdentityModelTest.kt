package io.github.stream29.kodex.rpc.models

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

class LoginIdentityModelTest {
    @Test
    fun canonicalKeysAreStableAndKeepTheirNamespace() {
        for (name in listOf("0", "a..b_-", "9" + "-".repeat(63), "g0000000-0000-0000-0000-000000000000")) {
            for (input in listOf(name, "  ${name.uppercase()} ")) {
                assertEquals(name, assertIs<LoginIdentity.Username>(parseLoginIdentity(input)).value)
            }
        }
        val label = "d".repeat(63)
        val longest = "x".repeat(64) + "@$label.$label." + "e".repeat(61)
        for (address in listOf("x@1.2", "a.b+tag_%@a--b.co", "ab@a-b.co", longest)) {
            for (input in listOf(address, " ${address.uppercase()}  ")) {
                assertEquals(address, assertIs<LoginIdentity.Email>(parseLoginIdentity(input)).value)
                assertEquals(address, parseOptionalEmail(input)?.value)
            }
        }
        assertNull(parseLoginIdentity(longest + "e"))
    }

    @Test
    fun invalidNonemptyInputIsNeverAnAbsentAddress() {
        for (input in listOf(null, "", "   ")) assertNull(parseOptionalEmail(input))
        assertNull(parseLoginIdentity(""))
        assertNull(parseLoginIdentity("   "))
        assertFailsWith<IllegalArgumentException> { parseOptionalEmail("username") }
        for (input in listOf(
            ".a", "-b", "_c", "a+b", "a".repeat(65), "ABCDEF01-2345-6789-ABCD-EF0123456789",
            "a b", "\tb", "a\n", "a\u0000", "a\u007f", "\u00a0b", "\u212A", "a@b.c\r", "é@b.c",
            "@a.b", "a@", "a@@b.c", "a@b", "a..b@c.d", ".a@b.c", "a.@b.c", "a!@b.c",
            "a@.b", "a@b.", "a@b..c", "a@-b.c", "a@b-.c", "a@b_c.d",
            "a".repeat(65) + "@b.c", "a@" + "b".repeat(64) + ".c",
        )) {
            assertNull(parseLoginIdentity(input))
            assertFailsWith<IllegalArgumentException> { parseOptionalEmail(input) }
        }
    }
}
