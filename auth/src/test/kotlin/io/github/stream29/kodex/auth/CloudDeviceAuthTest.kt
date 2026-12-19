package io.github.stream29.kodex.auth

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import kotlin.test.assertEquals
import kotlin.test.assertNull

val deviceAuthUnitTest by testSuite {
    test("canonicalize only valid user codes and reject inconsistent role bindings") {
        assertEquals("ABCD-2345", canonicalDeviceUserCode(" abcd2345 "))
        assertEquals("ABCD-2345", canonicalDeviceUserCode("abcd-2345"))
        assertNull(canonicalDeviceUserCode("<script>"))
        assertNull(DeviceTokenTarget.parse("frontend", "Laptop", "node"))
        assertNull(DeviceTokenTarget.parse("agent", "Laptop", null))
    }
}
