package io.github.stream29.kodex.auth

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

val tenantDeletionFenceModelTest by testSuite {
    test("active tenant with zero members is never deleted") {
        assertEquals(TenantDeletionStep.KeepActive, evaluateTenantDeletionStep(null, 0))
        assertEquals(TenantDeletionStep.KeepActive, evaluateTenantDeletionStep(null, 1))
        assertEquals(TenantDeletionStep.KeepActive, evaluateTenantDeletionStep(null, 5))
        assertTrue(canAcceptTenantMutation(null))
    }

    test("fenced tenant drains until zero remaining users then finalizes") {
        val fencedAt = Instant.fromEpochSeconds(1_700_000_000L)
        assertEquals(TenantDeletionStep.DrainMembers, evaluateTenantDeletionStep(fencedAt, 3))
        assertEquals(TenantDeletionStep.DrainMembers, evaluateTenantDeletionStep(fencedAt, 1))
        assertEquals(TenantDeletionStep.FinalizeTenant, evaluateTenantDeletionStep(fencedAt, 0))
        assertFalse(canAcceptTenantMutation(fencedAt))
    }
}
