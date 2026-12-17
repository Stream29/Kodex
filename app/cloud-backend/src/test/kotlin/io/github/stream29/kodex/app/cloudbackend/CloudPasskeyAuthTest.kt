package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertNull

val passkeyAuthUnitTest by testSuite {
    test("canonicalize the RP origin and only allow secure domains or localhost") {
        fun rp(scheme: String, host: String): PasskeyRelyingParty? {
            val url = "$scheme://$host"
            return PasskeyRelyingParty.from(EffectiveRequestOrigin(scheme, host, scheme == "https", url, url, false))
        }
        assertEquals(PasskeyRelyingParty("https://kodex.test", "kodex.test"), rp("https", "kodex.test:443"))
        assertEquals(PasskeyRelyingParty("http://localhost:9000", "localhost"), rp("http", "localhost:9000"))
        assertNull(rp("http", "kodex.test"))
        assertNull(rp("https", "127.0.0.1"))
    }
}
