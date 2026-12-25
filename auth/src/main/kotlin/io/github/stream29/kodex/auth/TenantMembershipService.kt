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
import io.github.stream29.kodex.rpc.models.IssuedTenantInvitation
import io.github.stream29.kodex.rpc.models.TenantInfo
import io.github.stream29.kodex.rpc.models.TenantInvitationInfo
import io.github.stream29.kodex.rpc.models.TenantMemberInfo
import io.github.stream29.kodex.rpc.models.preservesLastOwner
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

public data class TenantMembership(public val tenant: TenantInfo, public val members: List<TenantMemberInfo>)

public data class RemovalFence(public val owner: ResourceOwner.User, public val deletingAt: Instant)

/** Evaluate the requested transition against the locked active members of a single tenant. */
public fun requireMemberTransition(
    caller: UserContext, active: Collection<UserContext>, target: UserId, nextRole: TenantRole?,
) {
    if (caller.role != TenantRole.Owner || caller !in active) throw AuthRejected(AuthReason.FORBIDDEN)
    val member = active.singleOrNull { it.tenantId == caller.tenantId && it.userId == target }
        ?: throw AuthRejected(AuthReason.FORBIDDEN)
    val owners = active.count { it.tenantId == caller.tenantId && it.role == TenantRole.Owner }
    if (!preservesLastOwner(owners, member.role, nextRole)) throw AuthRejected(AuthReason.LAST_OWNER_PROTECTED)
}

public interface TenantStore {
    public suspend fun membership(caller: UserContext): TenantMembership
    public suspend fun rename(caller: UserContext, name: String)
    public suspend fun updateProfile(caller: UserContext, displayName: String)
    public suspend fun changeRole(caller: UserContext, target: UserId, role: TenantRole)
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

    public suspend fun rename(caller: UserContext, name: String) {
        require(name.isNotBlank() && '\u0000' !in name)
        store.rename(caller, name.trim())
    }

    public suspend fun updateProfile(caller: UserContext, displayName: String) {
        require('\u0000' !in displayName)
        store.updateProfile(caller, displayName.trim())
    }

    public suspend fun changeRole(caller: UserContext, target: UserId, role: TenantRole): Unit =
        store.changeRole(caller, target, role)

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
    public suspend fun pending(hash: String): TenantInvitationInfo?
    public suspend fun accept(hash: String, userId: UserId, displayName: String, passwordHash: String): UserContext?
}

public class TenantInvitationService(
    private val store: TenantInvitationStore,
    private val lookupLimiter: IpAttemptLimiter,
    private val acceptLimiter: IpAttemptLimiter,
) {
    private val permits = Semaphore(4)

    public suspend fun list(caller: UserContext): List<TenantInvitationInfo> {
        if (caller.role != TenantRole.Owner) throw AuthRejected(AuthReason.FORBIDDEN)
        return store.list(caller)
    }

    public suspend fun revoke(caller: UserContext, inviteId: String): Boolean {
        if (caller.role != TenantRole.Owner) throw AuthRejected(AuthReason.FORBIDDEN)
        return store.revoke(caller, inviteId)
    }

    public suspend fun create(caller: UserContext, request: CreateTenantInvitationRequest): IssuedTenantInvitation {
        if (caller.role != TenantRole.Owner) throw AuthRejected(AuthReason.FORBIDDEN)
        require(request.expiresInHours > 0)
        val token = randomUrlSafeToken(32)
        val info = store.issue(caller, request, sha256Hex(token))
        return IssuedTenantInvitation(info, token, "/invite#token=$token")
    }

    public suspend fun lookup(ip: String, token: String): TenantInvitationInfo {
        if (!lookupLimiter.tryAcquire(ip)) throw AuthRejected(AuthReason.RATE_LIMITED)
        return store.pending(sha256Hex(token)) ?: throw AuthRejected(AuthReason.INVALID_INVITATION)
    }

    public suspend fun accept(ip: String, request: AcceptTenantInvitationRequest): UserContext {
        if (!acceptLimiter.tryAcquire(ip)) throw AuthRejected(AuthReason.RATE_LIMITED)
        val hash = sha256Hex(request.token)
        if ('\u0000' in request.displayName || store.pending(hash) == null) throw AuthRejected(AuthReason.INVALID_INVITATION)
        if (!permits.tryAcquire()) throw AuthRejected(AuthReason.BUSY)
        val password = request.password.toCharArray()
        val passwordHash = try {
            if (!AdminPasswordHash.isValidNewPassword(password)) throw AuthRejected(AuthReason.INVALID_INVITATION)
            withContext(Dispatchers.Default) { AdminPasswordHash.hash(password) }
        } finally {
            password.fill('\u0000')
            permits.release()
        }
        return store.accept(hash, request.userId, request.displayName.trim(), passwordHash)
            ?: throw AuthRejected(AuthReason.INVALID_INVITATION)
    }
}
