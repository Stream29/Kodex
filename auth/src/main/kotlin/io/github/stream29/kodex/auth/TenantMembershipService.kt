package io.github.stream29.kodex.auth

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.rpc.models.AcceptTenantInvitationRequest
import io.github.stream29.kodex.rpc.models.CreateTenantInvitationRequest
import io.github.stream29.kodex.rpc.models.EmailCodeResult
import io.github.stream29.kodex.rpc.models.InviteEmailCodeRequest
import io.github.stream29.kodex.rpc.models.IssuedTenantInvitation
import io.github.stream29.kodex.rpc.models.LoginIdentity
import io.github.stream29.kodex.rpc.models.MemberRemovalResult
import io.github.stream29.kodex.rpc.models.TenantInfo
import io.github.stream29.kodex.rpc.models.TenantInvitationInfo
import io.github.stream29.kodex.rpc.models.TenantInvitationPreview
import io.github.stream29.kodex.rpc.models.TenantInvitationQuery
import io.github.stream29.kodex.rpc.models.TenantMemberInfo
import io.github.stream29.kodex.rpc.models.TenantTransitionOutcome
import io.github.stream29.kodex.rpc.models.canTransferTenantOwnership
import io.github.stream29.kodex.rpc.models.evaluateTenantMemberTransition
import io.github.stream29.kodex.rpc.models.normalizeDisplayName
import io.github.stream29.kodex.rpc.models.parseLoginIdentity
import io.github.stream29.kodex.rpc.models.parseOptionalEmail
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

public data class UserSessionProfile(
    public val user: UserContext,
    public val username: String,
    public val email: String?,
    public val displayName: String,
    public val tenantName: String,
)

public data class AcceptedTenantInvitation<out T : Any>(
    public val user: UserContext,
    public val issued: T,
) {
    override fun toString(): String = "AcceptedTenantInvitation(user=$user, issued=<redacted>)"
}

/**
 * Pending email-verification input for accepting a tenant invitation.
 * Binds one canonical [email] to its submitted 8-digit code and [EmailVerificationService] so
 * challenge target lookup and verification cannot diverge. This is unverified input, not a ticket.
 */
public class InvitationEmailCheck internal constructor(
    public val email: LoginIdentity.Email,
    private val code: String,
    private val emailVerification: EmailVerificationService,
) {
    init {
        require(isValidEmailVerificationCode(code)) { "Verification code must be 8 ASCII digits." }
    }

    /** Verifies [stored] against this bound [email], code, and [EmailPurpose.Invite]. */
    public fun verify(scope: EmailChallengeScope, stored: StoredEmailChallenge): EmailChallengeMatch =
        emailVerification.verifyChallenge(EmailPurpose.Invite, scope, email, code, stored)

    override fun toString(): String = "InvitationEmailCheck(email=<redacted>, code=<redacted>)"
}

public data class RemovalFence(public val owner: ResourceOwner.User, public val deletingAt: Instant)

/** Validate the transition against the tenant's locked active members and return the target's role before the change. */
public fun requireMemberTransition(
    caller: UserContext, active: Collection<UserContext>, target: UserId, nextRole: TenantRole?,
): TenantRole {
    if (!caller.role.canManageTenant || caller !in active) throw AuthRejected(AuthReason.FORBIDDEN)
    val member = active.singleOrNull { it.tenantId == caller.tenantId && it.userId == target }
        ?: throw AuthRejected(AuthReason.FORBIDDEN)
    return when (evaluateTenantMemberTransition(caller.role, member.role, nextRole, member.userId == caller.userId)) {
        TenantTransitionOutcome.Allowed -> member.role
        TenantTransitionOutcome.Forbidden -> throw AuthRejected(AuthReason.FORBIDDEN)
        TenantTransitionOutcome.OwnerProtected -> throw AuthRejected(AuthReason.LAST_OWNER_PROTECTED)
    }
}

/** Validate an atomic ownership transfer against the locked active members of a single tenant. */
public fun requireOwnershipTransfer(
    caller: UserContext, active: Collection<UserContext>, target: UserId,
) {
    if (caller.role != TenantRole.Owner || caller !in active) throw AuthRejected(AuthReason.FORBIDDEN)
    val member = active.singleOrNull { it.tenantId == caller.tenantId && it.userId == target }
        ?: throw AuthRejected(AuthReason.FORBIDDEN)
    if (!canTransferTenantOwnership(caller.role, member.role, member.userId == caller.userId)) {
        throw AuthRejected(AuthReason.FORBIDDEN)
    }
}

public interface TenantStore {
    /**
     * @throws AuthRejected with [AuthReason.FORBIDDEN] when [caller] is missing, fenced for deletion,
     * or no longer matches its current tenant or role.
     */
    public suspend fun tenant(caller: UserContext): TenantInfo
    /**
     * @throws AuthRejected with [AuthReason.FORBIDDEN] when [caller] is missing, fenced for deletion,
     * or no longer matches its current tenant or role.
     */
    public suspend fun members(caller: UserContext): List<TenantMemberInfo>
    public suspend fun sessionProfile(caller: UserContext): UserSessionProfile?
    public suspend fun rename(caller: UserContext, name: String)
    public suspend fun updateProfile(caller: UserContext, displayName: String)
    public suspend fun changeRole(caller: UserContext, target: UserId, role: TenantRole)
    public suspend fun transferOwnership(caller: UserContext, target: UserId)
    /**
     * Marks [target] as fenced for deletion in a transaction.
     * Implementations must also delete any `email_challenges` rows for [target] in the same transaction.
     */
    public suspend fun beginRemoval(caller: UserContext, target: UserId): RemovalFence
    public suspend fun pendingRemovals(): List<RemovalFence>
    /** Atomically settle events and delete only this fence. Return cleanup to run after commit. */
    public suspend fun finishRemoval(fence: RemovalFence): (suspend () -> Unit)?
}

public interface MembershipRuntime {
    /**
     * Retry-safe: act only on resources belonging to this removal, not a later reuse of the user ID.
     * Returns whether conditional final deletion may be attempted now: `true` only when no owned
     * Agent has an active Turn after the post-handoff check or the original fence no longer matches;
     * `false` leaves the fence for Worker recovery without calling final deletion.
     * When [waitForIdle] is true, wait for owned Agents to become idle before returning `true`;
     * when false, issue stop passes without waiting for active Turns to exit.
     * Failure leaves the fence for recovery.
     */
    public suspend fun revokeAndStop(fence: RemovalFence, waitForIdle: Boolean): Boolean
}

private val logger = KotlinLogging.logger {}

public class TenantMembershipService(private val store: TenantStore, private val runtime: MembershipRuntime) {
    public suspend fun tenant(caller: UserContext): TenantInfo = store.tenant(caller)

    public suspend fun members(caller: UserContext): List<TenantMemberInfo> = store.members(caller)

    public suspend fun sessionProfile(caller: UserContext): UserSessionProfile? = store.sessionProfile(caller)

    public suspend fun rename(caller: UserContext, name: String) {
        if (name.isBlank() || '\u0000' in name) throw AuthRejected(AuthReason.INVALID_INPUT)
        store.rename(caller, name.trim())
    }

    public suspend fun updateProfile(caller: UserContext, displayName: String) {
        val normalized = normalizeDisplayName(displayName) ?: throw AuthRejected(AuthReason.INVALID_INPUT)
        store.updateProfile(caller, normalized)
    }

    public suspend fun changeRole(caller: UserContext, target: UserId, role: TenantRole): Unit =
        store.changeRole(caller, target, role)

    public suspend fun transferOwnership(caller: UserContext, target: UserId): Unit =
        store.transferOwnership(caller, target)

    public suspend fun remove(caller: UserContext, target: UserId): MemberRemovalResult =
        drain(store.beginRemoval(caller, target), waitForIdle = false)

    /** Internal recovery entry point, never exposed as a business route. */
    public suspend fun resumeRemovals(shouldStop: () -> Boolean = { false }) {
        if (shouldStop()) return
        val fences = store.pendingRemovals()
        if (fences.isEmpty() || shouldStop()) return
        val next = AtomicInteger(0)
        coroutineScope {
            List(minOf(2, fences.size)) {
                async {
                    while (true) {
                        ensureActive()
                        if (shouldStop()) break
                        val fence = fences.getOrNull(next.getAndIncrement()) ?: break
                        try {
                            drain(fence, waitForIdle = true)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (handoff: StorageHandoff) {
                            throw handoff
                        } catch (failure: Exception) {
                            logger.warn(credentialFailure("Resuming member removal", failure)) { "Member remains fenced for retry." }
                        }
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun drain(fence: RemovalFence, waitForIdle: Boolean): MemberRemovalResult {
        if (!runtime.revokeAndStop(fence, waitForIdle = waitForIdle)) return MemberRemovalResult.Marked
        val cleanup = store.finishRemoval(fence) ?: return MemberRemovalResult.Removed
        try {
            cleanup()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (handoff: StorageHandoff) {
            throw handoff
        } catch (failure: Exception) {
            logger.warn(credentialFailure("Cleaning deleted member resources", failure)) { "Post-commit cleanup failed." }
        }
        return MemberRemovalResult.Removed
    }
}

public interface TenantInvitationStore {
    public suspend fun list(caller: UserContext, query: TenantInvitationQuery): List<TenantInvitationInfo>
    public suspend fun revoke(caller: UserContext, inviteId: String): Boolean
    public suspend fun issue(caller: UserContext, request: CreateTenantInvitationRequest, hash: String): TenantInvitationInfo
    /**
     * Looks up a pending invitation when global invitations are enabled without taking row locks.
     * Checks invitation policy and returns null when disabled or when no matching pending invitation exists.
     *
     * When [forPreview] is `true`, owner invitations are excluded in the same statement when the
     * invitation's tenant already has an active owner (`tenant_role = 'owner'` and
     * `deleting_at IS NULL`). When [forPreview] is `false`, that owner filter is omitted so
     * acceptance preflight preserves the transactional rejection behavior.
     */
    public suspend fun pending(hash: String, forPreview: Boolean): TenantInvitationPreview?

    /**
     * Accepts a pending invitation in one transaction.
     *
     * Locks invitation policy (`FOR SHARE`), active tenant (`FOR SHARE`, or `FOR UPDATE` for owner
     * invitations, requiring `deleting_at IS NULL`), and the pending invitation (`FOR UPDATE`, unaccepted
     * and `expires_at > clock_timestamp()` after lock acquisition), then rejects owner invitations when
     * an active owner already exists.
     *
     * - When [emailCheck] is null: does not touch `email_challenges`, inserts the user with
     *   `email = NULL` and `email_verified_at = NULL`, conditionally consumes the invitation checking
     *   `expires_at > clock_timestamp()`, invokes [issue] once in the same transaction (requiring a
     *   non-null result), and commits returning the accepted result. Pre-insert eligibility failures
     *   and post-insert consume failures throw [AuthRejected] ([AuthReason.FORBIDDEN] when the active
     *   tenant lock misses, otherwise [AuthReason.INVALID_INVITATION]); unique-key conflicts rethrow
     *   [AuthRejected] with [AuthReason.LOGIN_IDENTITY_UNAVAILABLE].
     * - When [emailCheck] is non-null: locks `email_challenges` for `invite_id` (`FOR UPDATE`),
     *   validates challenge expiry against PG `clock_timestamp()` and `attempts_left` in `1..5`, and
     *   invokes [InvitationEmailCheck.verify] with [EmailPurpose.Invite]:
     *   - [EmailChallengeMatch.TargetMismatch]: makes no mutation and returns null.
     *   - [EmailChallengeMatch.WrongCode]: decrements `attempts_left` (or deletes when
     *     `attempts_left == 1`), commits without throwing, and returns null.
     *   - [EmailChallengeMatch.Matched]: deletes the challenge row, inserts the user with
     *     `email = emailCheck.email.value`, updates `email_verified_at = clock_timestamp()` matching
     *     both `user_id` and `email`, conditionally consumes the invitation checking both invitation
     *     expiry and `challenge.expiresAt > clock_timestamp()` after the potentially blocking writes,
     *     invokes [issue] once in the same transaction (requiring a non-null result), and commits
     *     returning the accepted result. Pre-insert eligibility failures return null. Post-insert
     *     row-count/expiry failures and `users_username_key`/`users_email_key` conflicts roll back the
     *     entire transaction (including challenge deletion) and return null.
     *
     * Failures thrown by [issue] or other unexpected and cancellation exceptions roll back the entire
     * transaction and propagate unchanged in both modes.
     */
    public suspend fun <T : Any> accept(
        hash: String,
        username: LoginIdentity.Username,
        emailCheck: InvitationEmailCheck?,
        displayName: String,
        passwordHash: String,
        issue: AuthTransaction.() -> T,
    ): AcceptedTenantInvitation<T>?

    /**
     * In one transaction: lock invitation policy (`FOR SHARE`), tenant (`FOR SHARE`, `deleting_at IS NULL`),
     * and invitation (`FOR UPDATE`, unaccepted and `expires_at > clock_timestamp()`), verify tenant/role
     * match, and reject owner invitations with [EmailChallengeIssueOutcome.SubjectRejected] (without
     * touching `email_send_limits` or `email_challenges`) when the invitation's tenant already has an
     * active owner (`tenant_role = 'owner'` and `deleting_at IS NULL`). Only after eligibility passes:
     * lock/create both `email_send_limits` rows in PK order `(dimension, key_digest)` (`email` before
     * `invite`) using `INSERT ... ON CONFLICT DO UPDATE ... RETURNING`, enforce cooldown (60s across
     * window resets) and 5-per-hour window against PG `clock_timestamp()` (rolling back both rows on any
     * rejection), compute `expiresAt = min(clock_timestamp() + 600s, invitation.expiresAt)`, invoke
     * [prepare] with [EmailPurpose.Invite], upsert `email_challenges` on `invite_id`, and commit before
     * returning [EmailChallengeIssueOutcome.Issued]. Unexpected failures roll back and propagate.
     */
    public suspend fun issueEmailChallenge(
        tokenHash: String,
        emailDigest: ByteArray,
        prepare: (EmailChallengeScope, Instant) -> PreparedEmailChallenge,
    ): EmailChallengeIssueOutcome
}

public class TenantInvitationService(
    private val store: TenantInvitationStore,
    private val lookupLimiter: IpAttemptLimiter,
    private val acceptLimiter: IpAttemptLimiter,
    private val emailVerification: EmailVerificationService,
    private val areInvitationsEnabled: suspend () -> Boolean = { true },
) {
    private val permits = Semaphore(4)

    public suspend fun list(caller: UserContext, query: TenantInvitationQuery): List<TenantInvitationInfo> {
        if (!caller.role.canManageTenant) throw AuthRejected(AuthReason.FORBIDDEN)
        return store.list(caller, query)
    }

    public suspend fun revoke(caller: UserContext, inviteId: String): Boolean {
        if (!caller.role.canManageTenant) throw AuthRejected(AuthReason.FORBIDDEN)
        return store.revoke(caller, inviteId)
    }

    public suspend fun create(caller: UserContext, request: CreateTenantInvitationRequest): IssuedTenantInvitation {
        if (!caller.role.canManageTenant || request.role == TenantRole.Owner) throw AuthRejected(AuthReason.FORBIDDEN)
        if (!areInvitationsEnabled()) throw AuthRejected(AuthReason.INVALID_INVITATION)
        if (request.expiresInHours <= 0) throw AuthRejected(AuthReason.INVALID_INPUT)
        val token = randomUrlSafeToken(32)
        val info = store.issue(caller, request, sha256Hex(token))
        return IssuedTenantInvitation(info, token, "/invite#token=$token")
    }

    public suspend fun lookup(ip: String, token: String): TenantInvitationPreview {
        if (!lookupLimiter.tryAcquire(ip)) throw AuthRejected(AuthReason.RATE_LIMITED)
        val preview = store.pending(sha256Hex(token), forPreview = true) ?: throw AuthRejected(AuthReason.INVALID_INVITATION)
        return preview.copy(emailVerificationEnabled = emailVerification.isEnabled)
    }

    /**
     * Issues and attempts a single best-effort delivery of an [EmailPurpose.Invite] verification code
     * for a pending invitation without checking email occupancy.
     *
     * @throws AuthRejected with [AuthReason.EMAIL_VERIFICATION_DISABLED] when disabled,
     * [AuthReason.IP_ATTEMPT_UNAVAILABLE] when the send IP limiter fails without confirming admission,
     * [AuthReason.RATE_LIMITED] on IP/PG send limits, [AuthReason.INVALID_INPUT] on invalid email, or
     * [AuthReason.BUSY] when SMTP delivery slots are full.
     */
    public suspend fun sendEmailCode(ip: String, request: InviteEmailCodeRequest): EmailCodeResult {
        emailVerification.requireEnabled()
        emailVerification.acquireSendAttempt(ip)
        if (!areInvitationsEnabled()) return EmailCodeResult()
        val email = parseVerificationEmail(request.email) ?: throw AuthRejected(AuthReason.INVALID_INPUT)
        if (request.token.isBlank()) return EmailCodeResult()
        val hash = sha256Hex(request.token)
        return emailVerification.issueCode(EmailPurpose.Invite, email) { emailDigest, prepare ->
            store.issueEmailChallenge(hash, emailDigest, prepare)
        }
    }

    /**
     * Accepts a pending invitation. Omitting email is allowed even when email verification is disabled,
     * provided [AcceptTenantInvitationRequest.emailCode] is null. Supplying an email requires enabled
     * email verification and a valid 8-digit code.
     *
     * @return the accepted user and session issuer result, or null when email-verified acceptance is
     * deterministically rejected (wrong/expired/missing code, target mismatch, revoked/expired invitation
     * race, or identity conflict) without revealing the cause.
     * @throws AuthRejected with [AuthReason.IP_ATTEMPT_UNAVAILABLE] when the email verification IP limiter
     * fails without confirming admission (when email is supplied), alongside the existing rejection reasons.
     */
    public suspend fun <T : Any> accept(
        ip: String,
        request: AcceptTenantInvitationRequest,
        issue: AuthTransaction.() -> T,
    ): AcceptedTenantInvitation<T>? {
        if (!acceptLimiter.tryAcquire(ip)) throw AuthRejected(AuthReason.RATE_LIMITED)
        if (!areInvitationsEnabled()) throw AuthRejected(AuthReason.INVALID_INVITATION)
        val username = parseLoginIdentity(request.username) as? LoginIdentity.Username
            ?: throw AuthRejected(AuthReason.INVALID_INPUT)
        val email = try {
            parseOptionalEmail(request.email)
        } catch (_: IllegalArgumentException) {
            throw AuthRejected(AuthReason.INVALID_INPUT)
        }
        val displayName = normalizeDisplayName(request.displayName)
            ?: throw AuthRejected(AuthReason.INVALID_INPUT)
        val emailCheck = if (email == null) {
            if (request.emailCode != null) throw AuthRejected(AuthReason.INVALID_INPUT)
            null
        } else {
            emailVerification.requireEnabled()
            val supplied = request.emailCode ?: throw AuthRejected(AuthReason.INVALID_INPUT)
            if (!isValidEmailVerificationCode(supplied)) throw AuthRejected(AuthReason.INVALID_INPUT)
            emailVerification.acquireVerifyAttempt(ip)
            InvitationEmailCheck(email, supplied, emailVerification)
        }
        val hash = sha256Hex(request.token)
        if (store.pending(hash, forPreview = false) == null) throw AuthRejected(AuthReason.INVALID_INVITATION)
        if (!permits.tryAcquire()) throw AuthRejected(AuthReason.BUSY)
        val password = request.password.toCharArray()
        val passwordHash = try {
            if (!AdminPasswordHash.isValidNewPassword(password)) throw AuthRejected(AuthReason.INVALID_INPUT)
            withContext(Dispatchers.Default) { AdminPasswordHash.hash(password) }
        } finally {
            password.fill('\u0000')
            permits.release()
        }
        return store.accept(hash, username, emailCheck, displayName, passwordHash, issue)
    }
}
