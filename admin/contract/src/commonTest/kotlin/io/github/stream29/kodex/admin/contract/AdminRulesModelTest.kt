package io.github.stream29.kodex.admin.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.TenantRole.Admin
import io.github.stream29.kodex.identity.TenantRole.Member
import io.github.stream29.kodex.identity.TenantRole.Owner
import io.github.stream29.kodex.identity.UserId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val adminRulesModelTest by testSuite {
    test("admin role change truth table enforces deleting fence, owner replacement, and no-owner confirmation") {
        val alice = UserId("00000000-0000-4000-8000-000000000001")
        val bob = UserId("00000000-0000-4000-8000-000000000002")
        val roles = listOf(Owner, Admin, Member)
        for (targetRole in roles) for (deleting in listOf(false, true))
            for (activeOwner in listOf(null, alice, bob))
                for (nextRole in roles)
                    for (replace in listOf(false, true))
                        for (confirmNoOwner in listOf(false, true)) {
                            val expected = when {
                                deleting -> AdminRoleDecision.TargetDeleting
                                nextRole == Owner && activeOwner != null && activeOwner != alice ->
                                    if (replace) AdminRoleDecision.Allowed(activeOwner)
                                    else AdminRoleDecision.RequiresOwnerReplacementConfirmation(activeOwner)
                                nextRole == Owner -> AdminRoleDecision.Allowed(null)
                                targetRole == Owner && activeOwner == alice && !confirmNoOwner ->
                                    AdminRoleDecision.RequiresNoOwnerConfirmation
                                else -> AdminRoleDecision.Allowed(null)
                            }
                            assertEquals(
                                expected,
                                evaluateAdminRoleChange(alice, targetRole, deleting, activeOwner, nextRole, replace, confirmNoOwner),
                                "targetRole=$targetRole deleting=$deleting activeOwner=$activeOwner next=$nextRole replace=$replace confirm=$confirmNoOwner",
                            )
                        }
    }

    test("admin user deletion allows Last-Owner override only with explicit confirmation") {
        val alice = UserId("00000000-0000-4000-8000-000000000001")
        val bob = UserId("00000000-0000-4000-8000-000000000002")
        for (role in listOf(Owner, Admin, Member)) for (deleting in listOf(false, true))
            for (owner in listOf(null, alice, bob)) for (confirm in listOf(false, true)) {
                val expected = when {
                    deleting -> AdminRoleDecision.TargetDeleting
                    role == Owner && owner == alice && !confirm -> AdminRoleDecision.RequiresNoOwnerConfirmation
                    else -> AdminRoleDecision.Allowed(null)
                }
                assertEquals(expected, evaluateAdminUserDeletion(alice, role, deleting, owner, confirm))
            }
    }

    test("owner invite allowed only for active tenant without active owner") {
        assertTrue(canIssueAdminOwnerInvite(tenantDeleting = false, hasActiveOwner = false))
        assertFalse(canIssueAdminOwnerInvite(tenantDeleting = false, hasActiveOwner = true))
        assertFalse(canIssueAdminOwnerInvite(tenantDeleting = true, hasActiveOwner = false))
        assertFalse(canIssueAdminOwnerInvite(tenantDeleting = true, hasActiveOwner = true))
    }

    test("audit detail sanitization strips secret keys, control chars, and token-like values") {
        val raw = mapOf(
            "tenantId" to "t-1\n",
            "tokenId" to "tok-123",
            "sessionIdHash" to "abc123",
            "password" to "super-secret-password",
            "newPassword" to "super-secret-password",
            "adminToken" to "raw-token",
            "token" to "raw-token",
            "invitePath" to "/invite#token=secret",
            "name" to "Bearer sneaky",
            "reason" to "\$argon2id\$v=19\$m=19456",
            "mode" to "owner_invite",
            "unknownKey" to "dropped",
            "revokedTokens" to "2",
        )
        val sanitized = sanitizeAuditDetail(AdminAuditActions.TenantCreate, raw)
        assertEquals(
            mapOf(
                "tenantId" to "t-1",
                "tokenId" to "tok-123",
                "sessionIdHash" to "abc123",
                "mode" to "owner_invite",
                "revokedTokens" to "2",
            ),
            sanitized,
        )
    }

    test("admin cookie name stays isolated from business kodex_session") {
        assertEquals("kodex_admin_session", adminSessionCookieName(secure = false))
        assertEquals("__Host-kodex_admin_session", adminSessionCookieName(secure = true))
        assertFalse(adminSessionCookieName(false) == "kodex_session")
        assertFalse(adminSessionCookieName(true) == "kodex_session")
    }

    test("origin check fails closed for mutations and normalizes default ports") {
        assertTrue(isAllowedAdminMutationOrigin("GET", null, null, "https://admin.local"))
        assertTrue(isAllowedAdminMutationOrigin("HEAD", "https://evil.test", "cross-site", "https://admin.local"))
        assertFalse(isAllowedAdminMutationOrigin("POST", null, null, "https://admin.local"))
        assertTrue(isAllowedAdminMutationOrigin("POST", "https://admin.local:443", "same-origin", "https://ADMIN.local"))
        assertTrue(isAllowedAdminMutationOrigin("DELETE", null, "same-origin", "http://127.0.0.1:8444"))
        assertFalse(isAllowedAdminMutationOrigin("POST", "https://admin.local", "cross-site", "https://admin.local"))
        assertFalse(isAllowedAdminMutationOrigin("POST", "https://evil.local", "same-origin", "https://admin.local"))
        assertFalse(isAllowedAdminMutationOrigin("PATCH", "http://127.0.0.1:8444", null, "https://127.0.0.1:8444"))
    }
}
