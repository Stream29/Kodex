package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull

val contentEncodingNegotiationTest by testSuite {
    test("RFC 9110 Accept-Encoding negotiation handles missing, blank, q-weights, wildcard precedence, and 406") {
        val all = setOf(
            CloudWebContentEncoding.Brotli,
            CloudWebContentEncoding.Gzip,
            CloudWebContentEncoding.Identity,
        )
        val identityOnly = setOf(CloudWebContentEncoding.Identity)

        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(null, all))
        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(listOf(""), all))
        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(listOf("   "), all))
        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(listOf(", ,"), all))
        assertEquals(CloudWebContentEncoding.Brotli, negotiateContentEncoding(listOf("*"), all))
        assertEquals(CloudWebContentEncoding.Brotli, negotiateContentEncoding(listOf("gzip, br"), all))
        assertEquals(CloudWebContentEncoding.Gzip, negotiateContentEncoding(listOf("gzip;q=1.0, br;q=0.8"), all))
        assertEquals(CloudWebContentEncoding.Brotli, negotiateContentEncoding(listOf("br;q=0.5"), all))
        assertEquals(CloudWebContentEncoding.Brotli, negotiateContentEncoding(listOf("br;q=0.001"), all))
        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(listOf("br;q=0.5, identity;q=0.8"), all))
        assertEquals(CloudWebContentEncoding.Gzip, negotiateContentEncoding(listOf("gzip;q=1, *;q=0"), all))
        assertEquals(CloudWebContentEncoding.Gzip, negotiateContentEncoding(listOf("*;q=0, gzip;q=1"), all))
        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(listOf("identity;q=1, *;q=0"), all))
        assertEquals(CloudWebContentEncoding.Gzip, negotiateContentEncoding(listOf("br;q=0, *;q=0.5"), all))
        assertEquals(CloudWebContentEncoding.Gzip, negotiateContentEncoding(listOf("br;q=0.8, *"), all))
        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(listOf("deflate"), all))
        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(listOf("br;q=0, gzip;q=0"), all))
        assertNull(negotiateContentEncoding(listOf("*;q=0"), all))
        assertNull(negotiateContentEncoding(listOf("br;q=0, gzip;q=0, identity;q=0"), all))
        assertNull(negotiateContentEncoding(listOf("deflate, identity;q=0"), all))
        assertNull(negotiateContentEncoding(listOf("identity;q=0"), all))
        assertNull(negotiateContentEncoding(listOf("gzip;q=1, *;q=0"), identityOnly))
        assertEquals(CloudWebContentEncoding.Identity, negotiateContentEncoding(listOf("gzip, br"), identityOnly))
    }
}
