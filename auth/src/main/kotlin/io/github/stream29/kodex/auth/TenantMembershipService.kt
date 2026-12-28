package io.github.stream29.kodex.auth

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.models.AcceptTenantInvitationRequest
import io.github.stream29.kodex.rpc.models.CreateTenantInvitationRequest
import io.github.stream29.kodex.rpc.models.EmailCodeResult
import io.github.stream29.kodex.rpc.models.InviteEmailCodeRequest
import io.github.stream29.kodex.rpc.models.IssuedTenantInvitation
import io.github.stream29.kodex.rpc.models.LoginIdentity
import io.github.stream29.kodex.rpc.models.TenantInfo
import io.github.stream29.kodex.rpc.models.TenantInvitationInfo
import io.github.stream29.kodex.rpc.models.TenantInvitationPreview
import io.github.stream29.kodex.rpc.models.TenantMemberInfo
import io.github.stream29.kodex.rpc.models.TenantTransitionOutcome
import io.github.stream29.kodex.rpc.models.canTransferTenantOwnership
import io.github.stream29.kodex.rpc.models.evaluateTenantMemberTransition
import io.github.stream29.kodex.rpc.models.normalizeDisplayName
import io.github.stream29.kodex.rpc.models.parseLoginIdentity
import io.github.stream29.kodex.rpc.models.parseOptionalEmail
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

public data class TenantMembership(public val tenant: TenantInfo, public val members: List<TenantMemberInfo>)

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

public data class RemovalFence(public val owner: ResourceOwner.User, public val deletingAt: Instant)

/** Evaluate the requested transition against the locked active members of a single tenant. */
public fun requireMemberTransition(
    caller: UserContext, active: Collection<UserContext>, target: UserId, nextRole: TenantRole?,
) {
    if (!caller.role.canManageTenant || caller !in active) throw AuthRejected(AuthReason.FORBIDDEN)
    val member = active.singleOrNull { it.tenantId == caller.tenantId && it.userId == target }
        ?: throw AuthRejected(AuthReason.FORBIDDEN)
    when (evaluateTenantMemberTransition(caller.role, member.role, nextRole, member.userId == caller.userId)) {
        TenantTransitionOutcome.Allowed -> Unit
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
    public suspend fun membership(caller: UserContext): TenantMembership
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
    /** Retry-safe: act only on resources belonging to this removal, not a later reuse of the user ID. */
    public suspend fun revokeAndDisconnect(fence: RemovalFence)
    /** Must not return until no owned Agent has an active Turn. Failure leaves the fence for recovery. */
    public suspend fun stopAndAwaitIdle(fence: RemovalFence)
}

private val logger = KotlinLogging.logger {}

public class TenantMembershipService(private val store: TenantStore, private val runtime: MembershipRuntime) {
    public suspend fun membership(caller: UserContext): TenantMembership = store.membership(caller)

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

    public suspend fun remove(caller: UserContext, target: UserId): Unit = drain(store.beginRemoval(caller, target))

    /** Internal recovery entry point, never exposed as a business route. */
    public suspend fun resumeRemovals() {
        for (fence in store.pendingRemovals()) {
            try {
                drain(fence)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn(credentialFailure("Resuming member removal", failure)) { "Member remains fenced for retry." }
            }
        }
    }

    private suspend fun drain(fence: RemovalFence) {
        runtime.revokeAndDisconnect(fence)
        runtime.stopAndAwaitIdle(fence)
        val cleanup = store.finishRemoval(fence) ?: return
        try {
            cleanup()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(credentialFailure("Cleaning deleted member resources", failure)) { "Post-commit cleanup failed." }
        }
    }
}

public interface TenantInvitationStore {
    public suspend fun list(caller: UserContext): List<TenantInvitationInfo>
    public suspend fun revoke(caller: UserContext, inviteId: String): Boolean
    public suspend fun issue(caller: UserContext, request: CreateTenantInvitationRequest, hash: String): TenantInvitationInfo
    public suspend fun pending(hash: String): TenantInvitationPreview?

    /**
     * Accepts a pending invitation without an email address (`email = NULL`, `email_verified_at = NULL`).
     * Use [acceptWithEmail] whenever an email address is supplied.
     */
    public suspend fun <T : Any> accept(
        hash: String,
        username: LoginIdentity.Username,
        displayName: String,
        passwordHash: String,
        issue: AuthTransaction.() -> T,
    ): AcceptedTenantInvitation<T>

    /**
     * In one transaction: lock invitation policy (`FOR SHARE`), tenant (`FOR SHARE`, `deleting_at IS NULL`),
     * and invitation (`FOR UPDATE`, unaccepted and `expires_at > clock_timestamp()`), then lock/create both
     * `email_send_limits` rows in PK order `(dimension, key_digest)` (`email` before `invite`) using
     * `INSERT ... ON CONFLICT DO UPDATE ... RETURNING`, enforce cooldown (60s across window resets) and
     * 5-per-hour window against PG `clock_timestamp()` (rolling back both rows on any rejection), compute
     * `expiresAt = min(clock_timestamp() + 600s, invitation.expiresAt)`, invoke [prepare] with
     * [EmailPurpose.Invite], upsert `email_challenges` on `invite_id`, and commit before returning
     * [EmailChallengeIssueOutcome.Issued].
     */
    public suspend fun issueEmailChallenge(
        tokenHash: String,
        emailDigest: ByteArray,
        prepare: (EmailChallengeScope, Instant) -> PreparedEmailChallenge,
    ): EmailChallengeIssueOutcome

    /**
     * In one transaction: lock invitation policy (`FOR SHARE`), tenant (`FOR SHARE`, or `FOR UPDATE` for
     * owner invitations), invitation (`FOR UPDATE`, unaccepted and `expires_at > clock_timestamp()`), and
     * `email_challenges` for `invite_id` (`FOR UPDATE`). Validate challenge expiry against PG
     * `clock_timestamp()` and `attempts_left` in `1..5`, then invoke [verify]:
     * - [EmailChallengeMatch.TargetMismatch]: make no mutation and return null.
     * - [EmailChallengeMatch.WrongCode]: decrement `attempts_left` (or delete when `attempts_left == 1`),
     *   commit without throwing, and return null.
     * - [EmailChallengeMatch.Matched]: delete the challenge row, insert the user with `email = email.value`
     *   and `email_verified_at = clock_timestamp()`, conditionally consume the invitation checking both
     *   invitation expiry and `challenge.expiresAt > clock_timestamp()` after the potentially blocking
     *   unique-key insert, call [issue] in the same transaction, and commit returning the accepted result.
     *   On revocation/expiry/race or `users_username_key`/`users_email_key` conflict, roll back the entire
     *   transaction (including challenge deletion) and return null.
     */
    public suspend fun <T : Any> acceptWithEmail(
        hash: String,
        username: LoginIdentity.Username,
        email: LoginIdentity.Email,
        displayName: String,
        passwordHash: String,
        verify: (EmailChallengeScope, StoredEmailChallenge) -> EmailChallengeMatch,
        issue: AuthTransaction.() -> T,
    ): AcceptedTenantInvitation<T>?
}

public class TenantInvitationService(
    private val store: TenantInvitationStore,
    private val lookupLimiter: IpAttemptLimiter,
    private val acceptLimiter: IpAttemptLimiter,
    private val emailVerification: EmailVerificationService,
    private val areInvitationsEnabled: suspend () -> Boolean = { true },
) {
    private val permits = Semaphore(4)

    public suspend fun list(caller: UserContext): List<TenantInvitationInfo> {
        if (!caller.role.canManageTenant) throw AuthRejected(AuthReason.FORBIDDEN)
        return store.list(caller)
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
        if (!areInvitationsEnabled()) throw AuthRejected(AuthReason.INVALID_INVITATION)
        val preview = store.pending(sha256Hex(token)) ?: throw AuthRejected(AuthReason.INVALID_INVITATION)
        return preview.copy(emailVerificationEnabled = emailVerification.isEnabled)
    }

    /**
     * Issues and attempts a single best-effort delivery of an [EmailPurpose.Invite] verification code
     * for a pending invitation without checking email occupancy.
     *
     * @throws AuthRejected with [AuthReason.EMAIL_VERIFICATION_DISABLED] when disabled,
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
        val code = if (email == null) {
            if (request.emailCode != null) throw AuthRejected(AuthReason.INVALID_INPUT)
            null
        } else {
            emailVerification.requireEnabled()
            val supplied = request.emailCode ?: throw AuthRejected(AuthReason.INVALID_INPUT)
            if (!isValidEmailVerificationCode(supplied)) throw AuthRejected(AuthReason.INVALID_INPUT)
            emailVerification.acquireVerifyAttempt(ip)
            supplied
        }
        val hash = sha256Hex(request.token)
        if (store.pending(hash) == null) throw AuthRejected(AuthReason.INVALID_INVITATION)
        if (!permits.tryAcquire()) throw AuthRejected(AuthReason.BUSY)
        val password = request.password.toCharArray()
        val passwordHash = try {
            if (!AdminPasswordHash.isValidNewPassword(password)) throw AuthRejected(AuthReason.INVALID_INPUT)
            withContext(Dispatchers.Default) { AdminPasswordHash.hash(password) }
        } finally {
            password.fill('\u0000')
            permits.release()
        }
        return if (email == null) {
            store.accept(hash, username, displayName, passwordHash, issue)
        } else {
            val verifiedCode = checkNotNull(code)
            store.acceptWithEmail(
                hash = hash,
                username = username,
                email = email,
                displayName = displayName,
                passwordHash = passwordHash,
                verify = { scope, stored ->
                    emailVerification.verifyChallenge(EmailPurpose.Invite, scope, email, verifiedCode, stored)
                },
                issue = issue,
            )
        }
    }
}
