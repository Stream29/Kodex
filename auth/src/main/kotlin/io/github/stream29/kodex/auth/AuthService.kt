package io.github.stream29.kodex.auth

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.DeviceTokenRecord
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.backend.http.IssuedDeviceToken
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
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

public data class AdminAuthStatus(public val username: String?, public val passkeyAvailable: Boolean)

public data class AdminPasswordRecord(public val username: String, public val passwordHash: String) {
    override fun toString(): String = "AdminPasswordRecord(username=$username, passwordHash=<redacted>)"
}

public fun validAdminUsername(username: String): Boolean =
    username.length in 1..128 && username.none { it.isWhitespace() || it.isISOControl() }

public interface AdminUserStore {
    public fun status(): AdminAuthStatus
    public fun initialize(username: String, passwordHash: String): Boolean
    public fun read(): AdminPasswordRecord?
    public fun <T> issueIfUnchanged(previous: AdminPasswordRecord, issue: AuthTransaction.() -> T): T?
    public fun resetPassword(passwordHash: String, expected: AdminPasswordRecord? = null): Boolean
    public fun revokeBrowserSessions()
}

public class AuthService(
    internal val store: AdminUserStore,
    internal val tokens: AuthTokenStore,
    internal val passkeys: PasskeyStore,
    internal val devices: DeviceAuthStore,
    backendId: String,
    bootstrapCode: String?,
    private val limiter: IpAttemptLimiter,
) {
    private val webAuthn = PasskeyVerifier(backendId, store, passkeys, tokens)
    public fun loginOptions(rp: PasskeyRelyingParty): PasskeyLoginOptions? = webAuthn.loginOptions(rp)
    public fun registerOptions(rp: PasskeyRelyingParty, owner: String, label: String): PasskeyRegistrationOptions? =
        webAuthn.registerOptions(rp, owner, label)
    public fun register(rp: PasskeyRelyingParty, owner: String, request: PasskeyVerifyRequest): PasskeyInfo? =
        webAuthn.register(rp, owner, request)
    public fun login(rp: PasskeyRelyingParty, request: PasskeyVerifyRequest, ttlSeconds: Long): String? =
        webAuthn.login(rp, request, ttlSeconds)
    public fun status(): AdminAuthStatus = store.status()
    public fun logoutAllBrowserSessions(): Unit = store.revokeBrowserSessions()
    public fun listPasskeys(): List<PasskeyInfo> = passkeys.list()
    public fun deletePasskey(id: String): Boolean = passkeys.delete(id)
    public fun listTokens(): List<DeviceTokenRecord> = tokens.listTokens()
    public fun createToken(target: DeviceTokenTarget, expiresAt: Instant?): IssuedDeviceToken =
        tokens.issueToken(null, target, expiresAt)
    public fun revokeToken(id: String): Boolean = tokens.revokeToken(id.trim())
    public fun verifyDeviceToken(raw: String): DeviceTokenRecord? = tokens.verifyDeviceToken(raw)
    public fun verifyBrowserSession(id: String): VerifiedBrowserSession? = tokens.verifyBrowserSession(id)
    public fun revokeBrowserSession(id: String): Boolean = tokens.revokeBrowserSession(id)

    @Volatile private var bootstrapCodeHash = bootstrapCode?.let(::sha256Hex)
    private val hashPermits = Semaphore(4)

    public enum class Outcome { Allowed, Invalid, Limited, Busy, AlreadyConfigured }

    public suspend fun setup(ip: String, code: String, username: String, password: CharArray): Outcome {
        if (!hashPermits.tryAcquire()) return Outcome.Busy
        try {
            if (!limiter.tryAcquire(ip)) return Outcome.Limited
            val capability = bootstrapCodeHash ?: return Outcome.AlreadyConfigured
            if (!constantTimeEquals(capability, sha256Hex(code))) return Outcome.Invalid
            val passwordHash = withContext(Dispatchers.Default) { AdminPasswordHash.hash(password) }
            return if (store.initialize(username, passwordHash)) {
                bootstrapCodeHash = null
                Outcome.Allowed
            } else {
                Outcome.AlreadyConfigured
            }
        } finally {
            hashPermits.release()
        }
    }

    public suspend fun loginPassword(
        ip: String, username: String, password: CharArray, ttlSeconds: Long, issued: (String) -> Unit,
    ): Outcome = authenticate(ip, username, password) {
        issued(tokens.issueSession(this, BrowserAuthMethod.Password, ttlSeconds))
    }

    public suspend fun loginDevice(
        ip: String, username: String, password: CharArray, target: DeviceTokenTarget, issued: (IssuedDeviceToken) -> Unit,
    ): Outcome = authenticate(ip, username, password) { issued(tokens.issueToken(this, target)) }

    private suspend fun authenticate(
        ip: String,
        username: String,
        password: CharArray,
        issue: AuthTransaction.() -> Unit,
    ): Outcome {
        if (!hashPermits.tryAcquire()) return Outcome.Busy
        try {
            if (!limiter.tryAcquire(ip)) return Outcome.Limited
            val admin = store.read()
            val hashMatches = withContext(Dispatchers.Default) {
                AdminPasswordHash.verify(password, admin?.passwordHash ?: AdminPasswordHash.dummyHash)
            }
            if (!hashMatches || admin == null || !constantTimeEquals(admin.username, username)) return Outcome.Invalid
            return if (store.issueIfUnchanged(admin, issue) != null) Outcome.Allowed else Outcome.Invalid
        } finally {
            hashPermits.release()
        }
    }

    public suspend fun changePassword(ip: String, current: CharArray, replacement: CharArray): AccessPasswordChangeResult {
        if (!AdminPasswordHash.isValidNewPassword(replacement)) return AccessPasswordChangeResult.InvalidNewPassword
        if (!hashPermits.tryAcquire()) {
            rejectBusiness(BusinessErrorCode.BUSY, "Authentication service is busy. Try again shortly.")
        }
        try {
            if (!limiter.tryAcquire(ip)) return AccessPasswordChangeResult.RateLimited
            val admin = store.read() ?: return AccessPasswordChangeResult.Uninitialized
            val replacementHash = withContext(Dispatchers.Default) {
                if (AdminPasswordHash.verify(current, admin.passwordHash)) AdminPasswordHash.hash(replacement) else null
            } ?: return AccessPasswordChangeResult.WrongPassword
            return if (store.resetPassword(replacementHash, expected = admin)) {
                AccessPasswordChangeResult.Changed
            } else {
                AccessPasswordChangeResult.WrongPassword
            }
        } finally {
            hashPermits.release()
        }
    }
}
