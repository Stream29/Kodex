package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.TokenRole
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val cloudRemoteDispatchUnitTest by testSuite {
    test("CLI role grammar rejects invalid values") {
        assertEquals(TokenRole.FrontendClient, parseCliTokenRole("frontend"))
        assertEquals(TokenRole.FrontendClient, parseCliTokenRole("FrontendClient"))
        assertEquals(TokenRole.EnvironmentAgent, parseCliTokenRole("agent"))
        assertEquals(TokenRole.EnvironmentAgent, parseCliTokenRole("ENVIRONMENTAGENT"))
        assertFailsWith<IllegalArgumentException> { parseCliTokenRole("agentcli") }
        assertFailsWith<IllegalArgumentException> { parseCliTokenRole("admin") }
    }

}
