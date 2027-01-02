package io.github.stream29.kodex.frontend.webshell

/** Decision returned by pure production release candidate evaluation. */
public enum class CandidateVerdict {
    MATCHED,
    UPGRADE,
    PROMPT_ONLY,
}

/** Result of evaluating a proved server protocol and manifest against the current document. */
public data class CandidateEvaluation(
    public val verdict: CandidateVerdict,
    public val reason: String? = null,
)

/** Normalized fields of a Service Worker `prepare-update-result` reply. */
public data class PrepareUpdateReceipt(
    public val type: String?,
    public val committed: Boolean?,
    public val pointerSafe: Boolean?,
    public val serverRelease: String?,
    public val protocol: String?,
)

/** Normalized fields of a Service Worker `revalidate-release-result` reply. */
public data class RevalidateReleaseReceipt(
    public val type: String?,
    public val revoked: Boolean?,
    public val pointerSafe: Boolean?,
    public val serverRelease: String?,
    public val currentRelease: String?,
    public val reason: String?,
)

public expect fun isValidProtocolVersion(value: String?): Boolean
public expect fun parseVersionText(raw: String?): String?
public expect fun parseCanonicalSemver(value: String?): Triple<String, String, String>?
public expect fun compareCanonicalSemver(left: String?, right: String?): Int?

public expect fun evaluateProductionCandidate(
    docProtocol: String,
    docRelease: String,
    targetProtocol: String,
    manifestProtocol: String,
    manifestRelease: String,
    headerReleaseRaw: String? = null,
): CandidateEvaluation

public expect fun computePointerSafe(
    current: String?,
    currentDocRelease: String?,
    revoked: Boolean = false,
    noCacheOrCurrent: Boolean = false,
): Boolean

public expect fun isPrepareUpdateCommittedForTarget(
    receipt: PrepareUpdateReceipt?,
    targetRelease: String?,
    targetProtocol: String?,
): Boolean

public expect fun isRevalidatedForAutoReload(
    receipt: RevalidateReleaseReceipt?,
    targetRelease: String?,
): Boolean

public expect fun isRevalidatedPointerSafe(
    receipt: RevalidateReleaseReceipt?,
    docRelease: String?,
    isProductionManifest: Boolean,
): Boolean

public expect fun canCommitStagedRelease(
    epochBefore: Long,
    epochNow: Long,
    currentNow: String?,
    targetRelease: String,
): Boolean

public expect fun canRevokeStalePointer(
    epochBefore: Long,
    epochNow: Long,
    freshRelease: String,
    currentNow: String?,
): Boolean

public expect fun computeGcProtectedReleases(
    current: String?,
    activeStaging: Set<String>,
    clientReleases: Collection<String>,
    extraProtected: Collection<String> = emptyList(),
): Set<String>

public expect fun isAutoNavigationStillValid(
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
): Boolean

public expect fun isEmailCodeReplyFresh(
    sentSeq: Long,
    currentEmailEditSeq: Long,
    sentEmail: String,
    currentNormalizedEmail: String,
): Boolean
