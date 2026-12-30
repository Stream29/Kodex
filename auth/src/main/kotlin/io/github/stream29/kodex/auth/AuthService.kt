package io.github.stream29.kodex.auth

import io.github.stream29.kodex.backend.http.DeviceTokenRecord
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.backend.http.IssuedDeviceToken
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import io.github.stream29.kodex.rpc.models.LoginIdentity
import io.github.stream29.kodex.rpc.models.parseLoginIdentity
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters

public object AdminPasswordHash {
    private const val MemoryKiB = 19 * 1024
    private const val Iterations = 2
    private const val Parallelism = 1
    private const val SaltLength = 16
    private const val HashLength = 32
    private const val Prefix = "\$argon2id\$v=19\$m=$MemoryKiB,t=$Iterations,p=$Parallelism\$"
    private val random = SecureRandom()
    private val encoder = Base64.getEncoder().withoutPadding()
    private val decoder = Base64.getDecoder()
    // Unknown users still pay the same password verification cost.
    public val dummyHash: String = Prefix + encoder.encodeToString(ByteArray(SaltLength)) +
        "$" + encoder.encodeToString(ByteArray(HashLength))

    public fun isValidNewPassword(password: CharArray): Boolean =
        password.size in 12..1024 && password.any { !it.isWhitespace() }

    public fun hash(password: CharArray): String {
        require(isValidNewPassword(password)) { "Password must be 12–1024 characters and not blank." }
        val salt = ByteArray(SaltLength).also(random::nextBytes)
        val digest = derive(password, salt)
        return try {
            Prefix + encoder.encodeToString(salt) + "$" + encoder.encodeToString(digest)
        } finally {
            digest.fill(0)
        }
    }

    public fun verify(password: CharArray, phc: String): Boolean {
        if (password.size > 1024 || !phc.startsWith(Prefix)) return false
        val parts = phc.removePrefix(Prefix).split('$', limit = 3)
        if (parts.size != 2 || parts[0].length != 22 || parts[1].length != 43) return false
        val (salt, expected) = try {
            decoder.decode(parts[0]) to decoder.decode(parts[1])
        } catch (_: IllegalArgumentException) {
            return false
        }
        val digest = derive(password, salt)
        return try {
            MessageDigest.isEqual(digest, expected)
        } finally {
            digest.fill(0)
            expected.fill(0)
        }
    }

    private fun derive(password: CharArray, salt: ByteArray): ByteArray {
        val builder = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(MemoryKiB)
            .withIterations(Iterations)
            .withParallelism(Parallelism)
            .withSalt(salt)
        val parameters = builder.build()
        try {
            val generator = Argon2BytesGenerator()
            generator.init(parameters)
            return ByteArray(HashLength).also { generator.generateBytes(password, it) }
        } finally {
            parameters.clear()
            builder.clear()
        }
    }
}

public data class UserPasswordRecord(public val user: UserContext, public val passwordHash: String) {
    override fun toString(): String = "UserPasswordRecord(user=$user, passwordHash=<redacted>)"
}

public interface UserStore {
    public fun read(userId: UserId): UserPasswordRecord?
    public fun readByLogin(login: LoginIdentity): UserPasswordRecord?
    public fun <T> issueIfUnchanged(previous: UserPasswordRecord, issue: AuthTransaction.() -> T): T?
    /**
     * Updates the password hash only when the locked account matches [expected].
     * When [browser] is non-null, implementations must lock and validate that exact active browser
     * session for [expected]'s user (including its backing frontend device token when token-backed,
     * re-checking expiry after locking), delete that session in the same transaction, and throw
     * [AuthRejected] with [AuthReason.UNAUTHENTICATED] without changing the password if the session
     * is missing, expired, revoked, or mismatched.
     * Implementations must also revoke browser sessions and delete any `email_challenges` rows for
     * [expected]'s user in the same transaction.
     */
    public fun resetPassword(
        expected: UserPasswordRecord,
        passwordHash: String,
        browser: BusinessCredentialKey.Browser? = null,
    ): Boolean
    public fun revokeBrowserSessions(caller: UserContext)
}

public class AuthService(
    private val store: UserStore,
    internal val tokens: AuthTokenStore,
    internal val passkeys: PasskeyStore,
    internal val devices: DeviceAuthStore,
    backendId: String,
    private val limiter: IpAttemptLimiter,
) {
    private val webAuthn = PasskeyVerifier(backendId, store, passkeys, tokens)
    public fun loginOptions(rp: PasskeyRelyingParty): PasskeyLoginOptions? = webAuthn.loginOptions(rp)
    public fun registerOptions(rp: PasskeyRelyingParty, caller: UserContext, label: String): PasskeyRegistrationOptions? =
        webAuthn.registerOptions(rp, caller, label)
    public fun register(rp: PasskeyRelyingParty, caller: UserContext, request: PasskeyVerifyRequest): PasskeyInfo? =
        webAuthn.register(rp, caller, request)
    public fun login(rp: PasskeyRelyingParty, request: PasskeyVerifyRequest, ttlSeconds: Long): String? =
        webAuthn.login(rp, request, ttlSeconds)
    public fun logoutAllBrowserSessions(caller: UserContext): Unit = store.revokeBrowserSessions(caller)
    public fun listPasskeys(caller: UserContext): List<PasskeyInfo> = passkeys.list(caller.userId)
    public fun deletePasskey(caller: UserContext, id: String): Boolean = passkeys.delete(caller.userId, id)
    public fun listTokens(caller: UserContext): List<DeviceTokenRecord> = tokens.listTokens(caller)
    public fun createToken(
        caller: UserContext, target: DeviceTokenTarget, expiresAt: Instant?, scope: ResourceScope? = null,
    ): IssuedDeviceToken {
        val account = store.read(caller.userId)?.takeIf { it.user == caller }
            ?: throw AuthRejected(AuthReason.UNAUTHENTICATED)
        return store.issueIfUnchanged(account) { tokens.issueToken(this, target, scope, expiresAt) }
            ?: throw AuthRejected(AuthReason.FORBIDDEN)
    }
    public fun revokeToken(caller: UserContext, id: String): Boolean = tokens.revokeToken(caller, id.trim())
    public fun verifyDeviceToken(raw: String): VerifiedDeviceToken? = tokens.verifyDeviceToken(raw)
    public fun verifyBrowserSession(id: String): VerifiedBrowserSession? = tokens.verifyBrowserSession(id)
    public fun revokeBrowserSession(id: String): Boolean = tokens.revokeBrowserSession(id)

    private val hashPermits = Semaphore(4)

    public enum class Outcome { Allowed, Invalid, Limited, Busy }

    public suspend fun loginPassword(
        ip: String, login: String, password: CharArray, ttlSeconds: Long, issued: (String) -> Unit,
    ): Outcome = authenticate(ip, login, password, issued) {
        tokens.issueSession(this, BrowserAuthMethod.Password, ttlSeconds)
    }

    public suspend fun loginDevice(
        ip: String, login: String, password: CharArray, target: DeviceTokenTarget,
        scope: ResourceScope? = null, issued: (IssuedDeviceToken) -> Unit,
    ): Outcome = authenticate(ip, login, password, issued) { tokens.issueToken(this, target, scope) }

    private suspend fun <T : Any> authenticate(
        ip: String,
        login: String,
        password: CharArray,
        issued: (T) -> Unit,
        issue: AuthTransaction.() -> T?,
    ): Outcome {
        if (!hashPermits.tryAcquire()) return Outcome.Busy
        try {
            if (!limiter.tryAcquire(ip)) return Outcome.Limited
            val account = parseLoginIdentity(login)?.let(store::readByLogin)
            val hashMatches = withContext(Dispatchers.Default) {
                AdminPasswordHash.verify(password, account?.passwordHash ?: AdminPasswordHash.dummyHash)
            }
            if (!hashMatches || account == null) return Outcome.Invalid
            issued(store.issueIfUnchanged(account, issue) ?: return Outcome.Invalid)
            return Outcome.Allowed
        } finally {
            hashPermits.release()
        }
    }

    /**
     * Verifies [caller]'s current [password] outside any DB transaction, sharing password rate limiting
     * and hash concurrency permits. Hash permits are released before returning.
     *
     * @return the verified account snapshot, or null when [password] does not match.
     * @throws AuthRejected with [AuthReason.BUSY] when hash permits are exhausted,
     * [AuthReason.IP_ATTEMPT_UNAVAILABLE] when the password IP limiter fails without confirming admission,
     * [AuthReason.RATE_LIMITED] when the password IP limiter rejects, or
     * [AuthReason.UNAUTHENTICATED] when [caller] is missing or no longer matches.
     */
    public suspend fun verifyPassword(
        caller: UserContext,
        ip: String,
        password: CharArray,
    ): UserPasswordRecord? {
        if (!hashPermits.tryAcquire()) {
            throw AuthRejected(AuthReason.BUSY, "Authentication service is busy. Try again shortly.")
        }
        try {
            limiter.requireEmailAttempt(ip)
            val account = store.read(caller.userId)?.takeIf { it.user == caller }
                ?: throw AuthRejected(AuthReason.UNAUTHENTICATED)
            val matches = withContext(Dispatchers.Default) {
                AdminPasswordHash.verify(password, account.passwordHash)
            }
            return account.takeIf { matches }
        } finally {
            hashPermits.release()
        }
    }

    public suspend fun changePassword(
        caller: UserContext,
        ip: String,
        current: CharArray,
        replacement: CharArray,
        browser: BusinessCredentialKey.Browser? = null,
    ): AccessPasswordChangeResult {
        if (!AdminPasswordHash.isValidNewPassword(replacement)) return AccessPasswordChangeResult.InvalidNewPassword
        if (!hashPermits.tryAcquire()) {
            throw AuthRejected(AuthReason.BUSY, "Authentication service is busy. Try again shortly.")
        }
        try {
            if (!limiter.tryAcquire(ip)) return AccessPasswordChangeResult.RateLimited
            val account = store.read(caller.userId)?.takeIf { it.user == caller }
                ?: throw AuthRejected(AuthReason.UNAUTHENTICATED)
            val replacementHash = withContext(Dispatchers.Default) {
                if (AdminPasswordHash.verify(current, account.passwordHash)) AdminPasswordHash.hash(replacement) else null
            } ?: return AccessPasswordChangeResult.WrongPassword
            return if (store.resetPassword(account, replacementHash, browser)) {
                AccessPasswordChangeResult.Changed
            } else {
                AccessPasswordChangeResult.WrongPassword
            }
        } finally {
            hashPermits.release()
        }
    }
}
