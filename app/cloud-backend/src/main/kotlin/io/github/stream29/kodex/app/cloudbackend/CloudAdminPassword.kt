package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

internal object AdminPasswordHash {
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
    val dummyHash: String = Prefix + encoder.encodeToString(ByteArray(SaltLength)) +
        "$" + encoder.encodeToString(ByteArray(HashLength))

    fun isValidNewPassword(password: CharArray): Boolean =
        password.size in 12..1024 && password.any { !it.isWhitespace() }

    fun hash(password: CharArray): String {
        require(isValidNewPassword(password)) { "Password must be 12–1024 characters and not blank." }
        val salt = ByteArray(SaltLength).also(random::nextBytes)
        val digest = derive(password, salt)
        return try {
            Prefix + encoder.encodeToString(salt) + "$" + encoder.encodeToString(digest)
        } finally {
            digest.fill(0)
        }
    }

    fun verify(password: CharArray, phc: String): Boolean {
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

/** Sliding window includes in-flight attempts; success does not open a second guessing window. */
internal class PasswordAttemptLimiter(
    private val maxAttempts: Int = 10,
    private val windowNanos: Long = 5.minutes.inWholeNanoseconds,
    private val maxIps: Int = 8192,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val attempts = HashMap<String, ArrayDeque<Long>>()
    private var lastCleanup: Long? = null

    @Synchronized
    fun tryAcquire(ip: String): Boolean {
        val now = nanoTime()
        val previousCleanup = lastCleanup
        if (previousCleanup == null || now - previousCleanup >= windowNanos) {
            attempts.entries.removeIf { now - it.value.last() >= windowNanos }
            lastCleanup = now
        }
        val window = attempts[ip] ?: run {
            if (attempts.size >= maxIps) return false
            ArrayDeque<Long>().also { attempts[ip] = it }
        }
        while (window.isNotEmpty() && now - window.first() >= windowNanos) window.removeFirst()
        if (window.size >= maxAttempts) return false
        window.addLast(now)
        return true
    }
}

internal data class AdminAuthStatus(val username: String?, val passkeyAvailable: Boolean)

internal fun browserRevocationChannel(database: PostgresDatabase): String =
    "kodex_browser_revoked_${sha256Hex(database.config.schema).take(24)}"

internal class CloudAdminStore(private val database: PostgresDatabase) {
    fun status(): AdminAuthStatus = database.transaction {
        val username = CloudAdminUserTable.select(CloudAdminUserTable.username)
            .where { CloudAdminUserTable.id eq 1 }.singleOrNull()?.get(CloudAdminUserTable.username)
        AdminAuthStatus(username, username != null && !CloudWebAuthnCredentialsTable.selectAll().limit(1).empty())
    }

    fun initialize(username: String, passwordHash: String): Boolean = database.transaction {
        val now = Clock.System.now()
        CloudAdminUserTable.insertIgnore {
            it[id] = 1
            it[CloudAdminUserTable.username] = username
            it[CloudAdminUserTable.passwordHash] = passwordHash
            it[passwordUpdatedAt] = now
            it[createdAt] = now
        }.insertedCount == 1
    }

    fun read(): AdminPasswordRecord? = database.transaction { readAdmin() }

    fun <T> issueIfUnchanged(previous: AdminPasswordRecord, issue: JdbcTransaction.() -> T): T? =
        database.transaction {
            if (readAdmin(lock = true) != previous) null else issue()
        }

    fun resetPassword(passwordHash: String, expected: AdminPasswordRecord? = null): Boolean = database.transaction {
        val admin = readAdmin(lock = true) ?: return@transaction false
        if (expected != null && admin != expected) return@transaction false
        CloudAdminUserTable.update({ CloudAdminUserTable.id eq 1 }) {
            it[CloudAdminUserTable.passwordHash] = passwordHash
            it[passwordUpdatedAt] = Clock.System.now()
        }
        deleteBrowserSessions()
        true
    }

    fun revokeBrowserSessions(): Unit = database.transaction { deleteBrowserSessions() }

    private fun JdbcTransaction.deleteBrowserSessions() {
        CloudBrowserSessionsTable.deleteAll()
        // PostgreSQL delivers this only after the deletion commits; no credential is sent.
        exec("NOTIFY ${browserRevocationChannel(database)}")
    }

    private fun readAdmin(lock: Boolean = false): AdminPasswordRecord? {
        val query = CloudAdminUserTable.selectAll().where { CloudAdminUserTable.id eq 1 }
        return (if (lock) query.forUpdate() else query).singleOrNull()?.let {
            AdminPasswordRecord(it[CloudAdminUserTable.username], it[CloudAdminUserTable.passwordHash])
        }
    }
}

internal data class AdminPasswordRecord(val username: String, val passwordHash: String) {
    override fun toString(): String = "AdminPasswordRecord(username=$username, passwordHash=<redacted>)"
}

internal fun validAdminUsername(username: String): Boolean =
    username.length in 1..128 && username.none { it.isWhitespace() || it.isISOControl() }

internal class CloudPasswordAuth(
    private val store: CloudAdminStore,
    bootstrapCode: String?,
    private val limiter: PasswordAttemptLimiter = PasswordAttemptLimiter(),
) {
    @Volatile private var bootstrapCodeHash = bootstrapCode?.let(::sha256Hex)
    private val hashPermits = Semaphore(4)

    enum class Outcome { Allowed, Invalid, Limited, AlreadyConfigured }

    suspend fun setup(ip: String, code: String, username: String, password: CharArray): Outcome {
        if (!limiter.tryAcquire(ip)) return Outcome.Limited
        val capability = bootstrapCodeHash ?: return Outcome.AlreadyConfigured
        if (!constantTimeEquals(capability, sha256Hex(code))) return Outcome.Invalid
        if (!hashPermits.tryAcquire()) return Outcome.Limited
        try {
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

    suspend fun authenticate(
        ip: String,
        username: String,
        password: CharArray,
        issue: JdbcTransaction.(AdminPasswordRecord) -> Unit,
    ): Outcome {
        if (!limiter.tryAcquire(ip) || !hashPermits.tryAcquire()) return Outcome.Limited
        try {
            val admin = store.read()
            val hashMatches = withContext(Dispatchers.Default) {
                AdminPasswordHash.verify(password, admin?.passwordHash ?: AdminPasswordHash.dummyHash)
            }
            if (!hashMatches || admin == null || !constantTimeEquals(admin.username, username)) return Outcome.Invalid
            return if (store.issueIfUnchanged(admin) { issue(admin) } != null) Outcome.Allowed else Outcome.Invalid
        } finally {
            hashPermits.release()
        }
    }

    suspend fun changePassword(ip: String, current: CharArray, replacement: CharArray): AccessPasswordChangeResult {
        if (!AdminPasswordHash.isValidNewPassword(replacement)) return AccessPasswordChangeResult.InvalidNewPassword
        if (!limiter.tryAcquire(ip) || !hashPermits.tryAcquire()) return AccessPasswordChangeResult.RateLimited
        try {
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
