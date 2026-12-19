package io.github.stream29.kodex.app.sessiontabbar.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val sessionTabBarContractTest by de.infix.testBalloon.framework.core.testSuite {
    test("empty tabs and null selection represent the singleton New Session") {
        assertEquals(null, SessionTabBarState(emptyList(), null).selected)
        val persisted = SessionTabPresentation(SessionTabIdentity("persisted"), AgentId(1))
        assertEquals(null, SessionTabBarState(listOf(persisted), null).selected)
        assertFailsWith<IllegalArgumentException> {
            SessionTabBarState(emptyList(), persisted.identity)
        }
    }
    test("state preserves supplied ordering and exact selected identity") {
        val first = SessionTabPresentation(SessionTabIdentity("first"), AgentId(1))
        val second = SessionTabPresentation(SessionTabIdentity("second"), AgentId(2))
        val state = SessionTabBarState(listOf(first, second), second.identity)
        assertEquals(listOf(first, second), state.tabs)
        assertEquals(second.identity, state.selected)
        assertFailsWith<IllegalArgumentException> {
            SessionTabBarState(listOf(first, first), first.identity)
        }
    }

    test("selected identity must be admitted by the immutable snapshot") {
        val tab = SessionTabPresentation(SessionTabIdentity("only"), AgentId(1))
        assertFailsWith<IllegalArgumentException> {
            SessionTabBarState(listOf(tab), SessionTabIdentity("replacement"))
        }
        assertFailsWith<IllegalArgumentException> { SessionTabIdentity(" ") }
        assertEquals(AgentId(1), tab.agentId)
    }
}
