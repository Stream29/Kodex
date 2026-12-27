package io.github.stream29.kodex.admin.contract

import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId

private const val MaxAuditValueLength: Int = 256

private val SafeMethods: Set<String> = setOf("GET", "HEAD", "OPTIONS")

private val AllowedAuditKeys: Set<String> = setOf(
    "mode",
    "tenantId",
    "userId",
    "previousRole",
    "nextRole",
    "demotedOwnerId",
    "replaceExistingOwner",
    "confirmWithoutOwner",
    "inviteId",
    "role",
    "environmentId",
    "tokenId",
    "sessionIdHash",
    "revokedTokens",
    "revokedSessions",
    "revokedEnvironments",
    "deletedInvitations",
    "fencedUsers",
    "invitationsEnabled",
    "previousInvitationsEnabled",
    "expiresInHours",
    "reason",
    "count",
    "name",
    "alreadyDeleting",
)

private val ForbiddenSecretSubstrings: List<String> = listOf(
    "password",
    "secret",
    "token",
    "cookie",
    "authorization",
    "phc",
    "hash",
    "credential",
    "invitepath",
    "privatekey",
)

private val ForbiddenValuePrefixes: List<String> = listOf(
    "\$argon2",
    "bearer ",
    "kdx_",
)

public actual fun evaluateAdminRoleChange(
    targetUserId: UserId,
    targetRole: TenantRole,
    targetDeleting: Boolean,
    activeOwnerId: UserId?,
    nextRole: TenantRole,
    replaceExistingOwner: Boolean,
    confirmWithoutOwner: Boolean,
): AdminRoleDecision {
    if (targetDeleting) return AdminRoleDecision.TargetDeleting
    if (nextRole == TenantRole.Owner) {
        if (activeOwnerId != null && activeOwnerId != targetUserId) {
            return if (replaceExistingOwner) {
                AdminRoleDecision.Allowed(demoteOwnerId = activeOwnerId)
            } else {
                AdminRoleDecision.RequiresOwnerReplacementConfirmation(activeOwnerId)
            }
        }
        return AdminRoleDecision.Allowed(demoteOwnerId = null)
    }
    if (targetRole == TenantRole.Owner && activeOwnerId == targetUserId && !confirmWithoutOwner) {
        return AdminRoleDecision.RequiresNoOwnerConfirmation
    }
    return AdminRoleDecision.Allowed(demoteOwnerId = null)
}

public actual fun evaluateAdminUserDeletion(
    targetUserId: UserId,
    targetRole: TenantRole,
    targetDeleting: Boolean,
    activeOwnerId: UserId?,
    confirmWithoutOwner: Boolean,
): AdminRoleDecision {
    if (targetDeleting) return AdminRoleDecision.TargetDeleting
    if (targetRole == TenantRole.Owner && activeOwnerId == targetUserId && !confirmWithoutOwner) {
        return AdminRoleDecision.RequiresNoOwnerConfirmation
    }
    return AdminRoleDecision.Allowed(demoteOwnerId = null)
}

public actual fun canIssueAdminOwnerInvite(
    tenantDeleting: Boolean,
    hasActiveOwner: Boolean,
): Boolean = !tenantDeleting && !hasActiveOwner

public actual fun sanitizeAuditDetail(
    @Suppress("UNUSED_PARAMETER") action: String,
    raw: Map<String, String>,
): Map<String, String> = buildMap {
    for ((rawKey, rawValue) in raw) {
        val key = rawKey.trim()
        if (key !in AllowedAuditKeys) continue
        val lowerKey = key.lowercase()
        // `tokenId`, `sessionIdHash`, and `revokedTokens` are explicitly allowlisted non-secret fields; block all other secret-like keys.
        if (key != "tokenId" && key != "sessionIdHash" && key != "revokedTokens" && ForbiddenSecretSubstrings.any { it in lowerKey }) continue
        val cleaned = rawValue.filterNot { it.isISOControl() }.trim()
        if (cleaned.isEmpty()) continue
        val lowerVal = cleaned.lowercase()
        if (ForbiddenValuePrefixes.any { lowerVal.startsWith(it) } || "#token=" in lowerVal) continue
        put(key, if (cleaned.length > MaxAuditValueLength) cleaned.substring(0, MaxAuditValueLength) else cleaned)
    }
}

public actual fun adminSessionCookieName(secure: Boolean): String =
    if (secure) AdminRoutes.SecureSessionCookieName else AdminRoutes.PlainSessionCookieName

public actual fun isAllowedAdminMutationOrigin(
    method: String,
    originHeader: String?,
    secFetchSite: String?,
    expectedOrigin: String,
): Boolean {
    if (method.trim().uppercase() in SafeMethods) return true
    val expected = normalizeOrigin(expectedOrigin) ?: return false
    val fetchSite = secFetchSite?.trim()?.lowercase()
    if (fetchSite != null && fetchSite.isNotEmpty() && fetchSite != "same-origin") return false
    val origin = originHeader?.trim()?.takeIf { it.isNotEmpty() }
    if (origin != null) {
        val normalized = normalizeOrigin(origin) ?: return false
        return normalized == expected
    }
    return fetchSite == "same-origin"
}

private fun normalizeOrigin(raw: String): String? {
    val trimmed = raw.trim().trimEnd('/')
    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0) return null
    val scheme = trimmed.substring(0, schemeEnd).lowercase()
    if (scheme != "http" && scheme != "https") return null
    val authority = trimmed.substring(schemeEnd + 3)
    if (authority.isEmpty() || authority.any { it == '/' || it == '?' || it == '#' || it == '@' || it.isWhitespace() || it.isISOControl() }) {
        return null
    }
    val (hostPart, portPart) = if (authority.startsWith("[")) {
        val close = authority.indexOf(']')
        if (close <= 1) return null
        val host = authority.substring(0, close + 1).lowercase()
        val rest = authority.substring(close + 1)
        when {
            rest.isEmpty() -> host to null
            rest.startsWith(":") -> host to rest.substring(1)
            else -> return null
        }
    } else {
        val colon = authority.indexOf(':')
        if (colon < 0) authority.lowercase() to null
        else {
            if (authority.indexOf(':', colon + 1) >= 0) return null
            authority.substring(0, colon).lowercase() to authority.substring(colon + 1)
        }
    }
    if (hostPart.isEmpty()) return null
    val port = if (portPart == null) {
        null
    } else {
        if (portPart.isEmpty() || !portPart.all { it in '0'..'9' }) return null
        val parsed = portPart.toIntOrNull() ?: return null
        if (parsed !in 1..65535) return null
        parsed
    }
    val defaultPort = if (scheme == "https") 443 else 80
    val suffix = if (port == null || port == defaultPort) "" else ":$port"
    return "$scheme://$hostPart$suffix"
}
