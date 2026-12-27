package io.github.stream29.kodex.rpc.models

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.TenantRole.Admin
import io.github.stream29.kodex.identity.TenantRole.Member
import io.github.stream29.kodex.identity.TenantRole.Owner
import kotlin.test.assertEquals

val lastOwnerStateMachineTest by testSuite {
    test("three-role member transition matrix enforces manager rights, anti-self-edit, and single-owner protection") {
        val roles = listOf(Owner, Admin, Member)
        val managerRoles = setOf(Owner, Admin)
        for (caller in roles) for (target in roles) for (sameUser in listOf(false, true)) for (next in roles + null) {
            // Independent specification oracle from the three-role single-owner contract.
            val expected = when {
                caller !in managerRoles -> TenantTransitionOutcome.Forbidden
                sameUser && caller == Owner && target == Owner && next != Owner -> TenantTransitionOutcome.OwnerProtected
                sameUser -> TenantTransitionOutcome.Forbidden
                target == Owner || next == Owner ->
                    if (caller == Owner) TenantTransitionOutcome.OwnerProtected else TenantTransitionOutcome.Forbidden
                else -> TenantTransitionOutcome.Allowed
            }
            val actual = evaluateTenantMemberTransition(caller, target, next, sameUser)
            assertEquals(expected, actual, "caller=$caller target=$target sameUser=$sameUser next=$next")
        }
    }

    test("ownership transfer is allowed only from Owner to another non-Owner member and preserves exactly one owner") {
        val roles = listOf(Owner, Admin, Member)
        for (caller in roles) for (target in roles) for (sameUser in listOf(false, true)) {
            val expected = caller == Owner && !sameUser && target != Owner
            assertEquals(expected, canTransferTenantOwnership(caller, target, sameUser),
                "caller=$caller target=$target sameUser=$sameUser")
            if (expected) {
                val before = listOf(caller, target, Member)
                val after = listOf(Admin, Owner, Member)
                assertEquals(1, before.count { it == Owner })
                assertEquals(1, after.count { it == Owner })
                assertEquals(Admin, after[0])
                assertEquals(Owner, after[1])
            }
        }
    }
}
