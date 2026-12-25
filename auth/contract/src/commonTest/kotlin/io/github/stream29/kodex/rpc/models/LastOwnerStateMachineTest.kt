package io.github.stream29.kodex.rpc.models

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.TenantRole.Member
import io.github.stream29.kodex.identity.TenantRole.Owner
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val lastOwnerStateMachineTest by testSuite {
    test("an active tenant can change or remove a member exactly when an owner survives") {
        val roles = listOf(Owner, Member)
        for (a in roles) for (b in roles) for (c in roles) {
            val before = listOf(a, b, c)
            if (Owner !in before) continue
            for (target in before.indices) for (next in roles + null) {
                val after = before.toMutableList()
                if (next == null) after.removeAt(target) else after[target] = next
                val allowed = preservesLastOwner(before.count { it == Owner }, before[target], next)
                assertEquals(Owner in after, allowed, "$before -> $after")
            }
        }
    }

    test("a deletion fence removes its owner from the next decision immediately") {
        assertTrue(preservesLastOwner(2, Owner, null))
        for (next in listOf<TenantRole?>(Member, null)) {
            assertFalse(preservesLastOwner(1, Owner, next))
            assertFalse(preservesLastOwner(0, Member, next))
        }
    }
}
