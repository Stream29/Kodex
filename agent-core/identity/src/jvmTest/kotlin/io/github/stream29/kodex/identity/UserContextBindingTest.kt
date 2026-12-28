package io.github.stream29.kodex.identity

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

val userContextBindingTest by testSuite {
    test("the first bound caller survives execution identity changes and restores to unbound") {
        val caller = UserContext(UserId("00000000-0000-4000-8000-000000000001"), TenantId("00000000-0000-4000-8000-000000000011"), TenantRole.Member)
        val owner = caller.copy(userId = UserId("00000000-0000-4000-8000-000000000002"), role = TenantRole.Owner)
        assertFailsWith<IllegalStateException> { originalAgentCaller() }
        withContext(userContextElement(caller)) {
            assertEquals(caller, originalAgentCaller())
            withContext(originalAgentCallerElement(caller) + userContextElement(owner)) {
                assertEquals(owner, currentUser())
                withContext(Dispatchers.Default + originalAgentCallerElement(owner)) {
                    assertEquals(caller, originalAgentCaller())
                    assertEquals(owner, currentUser())
                }
            }
            withContext(userContextElement(owner)) {
                assertEquals(owner, originalAgentCaller())
            }
        }
        assertFailsWith<IllegalStateException> { originalAgentCaller() }
    }

    test("interleaved principals restore their enclosing binding after suspension and failure") {
        val caller = UserContext(UserId("00000000-0000-4000-8000-000000000001"), TenantId("00000000-0000-4000-8000-000000000011"), TenantRole.Owner)
        val agent = caller.copy(userId = UserId("00000000-0000-4000-8000-000000000003"), role = TenantRole.Member)
        assertFailsWith<IllegalStateException> { currentUser() }
        coroutineScope {
            val resume = CompletableDeferred<Unit>()
            val turn = async(userContextElement(agent), start = CoroutineStart.UNDISPATCHED) {
                assertEquals(agent, currentUser())
                resume.await()
                withContext(Dispatchers.Default) { assertEquals(agent, currentUser()) }
                assertFailsWith<IllegalArgumentException> {
                    withContext(userContextElement(caller)) {
                        assertEquals(caller, currentUser())
                        throw IllegalArgumentException()
                    }
                }
                currentUser()
            }
            assertNull(currentUserOrNull())
            withContext(userContextElement(caller)) {
                resume.complete(Unit)
                assertEquals(agent, turn.await())
                assertEquals(caller, currentUser())
            }
        }
        assertNull(currentUserOrNull())
    }
}
