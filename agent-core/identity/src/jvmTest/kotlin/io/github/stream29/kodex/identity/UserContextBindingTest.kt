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
    test("interleaved principals restore their enclosing binding after suspension and failure") {
        val caller = UserContext(UserId("caller"), TenantId("t"), TenantRole.Owner)
        val agent = caller.copy(userId = UserId("agent"), role = TenantRole.Member)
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
