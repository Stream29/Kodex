package io.github.stream29.kodex.frontend.webshell

private val canonicalSemverRegex = Regex("^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$")

public actual fun isValidProtocolVersion(value: String?): Boolean {
    if (value == null || value.length !in 1..128) return false
    return value.none { ch ->
        ch.isWhitespace() || ch in '\u0000'..'\u001F' || ch in '\u007F'..'\u009F'
    }
}

public actual fun parseVersionText(raw: String?): String? {
    if (raw == null || !raw.endsWith('\n') || '\r' in raw) return null
    val version = raw.dropLast(1)
    if (version.isEmpty() || '\n' in version || !isValidProtocolVersion(version)) return null
    return version
}

public actual fun parseCanonicalSemver(value: String?): Triple<String, String, String>? {
    if (value == null) return null
    val match = canonicalSemverRegex.matchEntire(value) ?: return null
    return Triple(match.groupValues[1], match.groupValues[2], match.groupValues[3])
}

private fun compareDecimalSegment(left: String, right: String): Int {
    if (left.length != right.length) return if (left.length < right.length) -1 else 1
    if (left == right) return 0
    return if (left < right) -1 else 1
}

public actual fun compareCanonicalSemver(left: String?, right: String?): Int? {
    val a = parseCanonicalSemver(left) ?: return null
    val b = parseCanonicalSemver(right) ?: return null
    val c0 = compareDecimalSegment(a.first, b.first)
    if (c0 != 0) return c0
    val c1 = compareDecimalSegment(a.second, b.second)
    if (c1 != 0) return c1
    return compareDecimalSegment(a.third, b.third)
}

public actual fun evaluateProductionCandidate(
    docProtocol: String,
    docRelease: String,
    targetProtocol: String,
    manifestProtocol: String,
    manifestRelease: String,
    headerReleaseRaw: String?,
): CandidateEvaluation {
    if (manifestProtocol != targetProtocol) {
        return CandidateEvaluation(CandidateVerdict.PROMPT_ONLY, "protocol-manifest-mismatch")
    }
    val headerValue = headerReleaseRaw?.trim().orEmpty()
    if (isHex64(headerValue) && headerValue != manifestRelease) {
        return CandidateEvaluation(CandidateVerdict.PROMPT_ONLY, "header-manifest-mismatch")
    }
    if (targetProtocol == docProtocol && manifestRelease == docRelease) {
        return CandidateEvaluation(CandidateVerdict.MATCHED)
    }
    if (targetProtocol == docProtocol && manifestRelease != docRelease) {
        return CandidateEvaluation(CandidateVerdict.PROMPT_ONLY, "same-version-different-release")
    }
    if (targetProtocol != docProtocol && manifestRelease == docRelease) {
        return CandidateEvaluation(CandidateVerdict.PROMPT_ONLY, "protocol-without-release-change")
    }
    val cmp = compareCanonicalSemver(targetProtocol, docProtocol)
    return when (cmp) {
        1 -> CandidateEvaluation(CandidateVerdict.UPGRADE)
        -1 -> CandidateEvaluation(CandidateVerdict.PROMPT_ONLY, "downgrade")
        else -> CandidateEvaluation(CandidateVerdict.PROMPT_ONLY, "non-canonical-semver")
    }
}

public actual fun computePointerSafe(
    current: String?,
    currentDocRelease: String?,
    revoked: Boolean,
    noCacheOrCurrent: Boolean,
): Boolean {
    val validDocRelease = currentDocRelease?.takeIf(::isHex64)
    if (validDocRelease != null) {
        return current == null || (isHex64(current) && current != validDocRelease)
    }
    return noCacheOrCurrent || revoked
}

public actual fun isPrepareUpdateCommittedForTarget(
    receipt: PrepareUpdateReceipt?,
    targetRelease: String?,
    targetProtocol: String?,
): Boolean {
    if (receipt == null || receipt.type != "prepare-update-result") return false
    if (receipt.committed != true || receipt.pointerSafe != true) return false
    if (!isHex64(targetRelease)) return false
    if (receipt.serverRelease != targetRelease) return false
    if (receipt.protocol != null && receipt.protocol != targetProtocol) return false
    return true
}

public actual fun isRevalidatedForAutoReload(
    receipt: RevalidateReleaseReceipt?,
    targetRelease: String?,
): Boolean {
    if (receipt == null || receipt.type != "revalidate-release-result") return false
    if (receipt.pointerSafe == false) return false
    val validTarget = isHex64(targetRelease)
    if (receipt.serverRelease != null && (!validTarget || receipt.serverRelease != targetRelease)) {
        return false
    }
    val hasCurrent = receipt.currentRelease != null
    if (receipt.revoked == true) {
        if (hasCurrent) return false
        return receipt.reason == null || receipt.reason == "revoked"
    }
    if (receipt.revoked != false) return false
    if (receipt.reason == "no-cache" || receipt.reason == "no-current") {
        return !hasCurrent
    }
    if (validTarget &&
        receipt.currentRelease == targetRelease &&
        (receipt.reason == null || receipt.reason == "already-current")
    ) {
        return true
    }
    return false
}

public actual fun isRevalidatedPointerSafe(
    receipt: RevalidateReleaseReceipt?,
    docRelease: String?,
    isProductionManifest: Boolean,
): Boolean {
    if (receipt == null || receipt.type != "revalidate-release-result") return false
    if (receipt.pointerSafe != null) return receipt.pointerSafe
    if (receipt.revoked == true) return true
    if (receipt.revoked != false) return false
    if (receipt.reason == "no-cache" || receipt.reason == "no-current") return true
    return receipt.reason == null &&
        isProductionManifest &&
        isHex64(docRelease) &&
        isHex64(receipt.serverRelease) &&
        receipt.serverRelease != docRelease
}

public actual fun canCommitStagedRelease(
    epochBefore: Long,
    epochNow: Long,
    currentNow: String?,
    targetRelease: String,
): Boolean = isHex64(targetRelease) && (epochNow == epochBefore || currentNow == targetRelease)

public actual fun canRevokeStalePointer(
    epochBefore: Long,
    epochNow: Long,
    freshRelease: String,
    currentNow: String?,
): Boolean = epochNow == epochBefore && isHex64(freshRelease) && isHex64(currentNow) && freshRelease != currentNow

public actual fun computeGcProtectedReleases(
    current: String?,
    activeStaging: Set<String>,
    clientReleases: Collection<String>,
    extraProtected: Collection<String>,
): Set<String> = buildSet {
    current?.takeIf(::isHex64)?.let(::add)
    activeStaging.filter(::isHex64).forEach(::add)
    clientReleases.filter(::isHex64).forEach(::add)
    extraProtected.filter(::isHex64).forEach(::add)
}

public actual fun isAutoNavigationStillValid(
    confirmedLockId: Long,
    activeLockId: Long?,
    confirmedRevoked: Boolean,
    confirmedDocId: String,
    currentDocId: String,
    confirmedOwnerGen: Long,
    currentOwnerGen: Long,
    confirmedActivationGen: Long,
    currentActivationGen: Long,
    sameIdentity: Boolean,
    controllerUnchanged: Boolean,
): Boolean = !confirmedRevoked &&
    activeLockId == confirmedLockId &&
    confirmedDocId == currentDocId &&
    confirmedOwnerGen == currentOwnerGen &&
    confirmedActivationGen == currentActivationGen &&
    sameIdentity &&
    controllerUnchanged

public actual fun isEmailCodeReplyFresh(
    sentSeq: Long,
    currentEmailEditSeq: Long,
    sentEmail: String,
    currentNormalizedEmail: String,
): Boolean = sentSeq == currentEmailEditSeq && sentEmail.isNotEmpty() && sentEmail == currentNormalizedEmail
