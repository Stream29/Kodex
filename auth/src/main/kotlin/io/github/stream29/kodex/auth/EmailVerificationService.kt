package io.github.stream29.kodex.auth

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.models.AccountEmailCodeRequest
import io.github.stream29.kodex.rpc.models.AccountEmailStatus
import io.github.stream29.kodex.rpc.models.ConfirmEmailRequest
import io.github.stream29.kodex.rpc.models.EmailCodeResult
import io.github.stream29.kodex.rpc.models.EmailConfirmation
import io.github.stream29.kodex.rpc.models.EmailDelivery
import io.github.stream29.kodex.rpc.models.LoginIdentity
import io.github.stream29.kodex.rpc.models.parseLoginIdentity
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private val emailVerificationLogger = KotlinLogging.logger {}
private val emailCodeRandom: SecureRandom = SecureRandom()

private const val LimitKeyDomain: String = "kodex:email-send-limit:v1"
private const val TargetDigestDomain: String = "kodex:email-challenge-target:v1"
private const val CodeMacDomain: String = "kodex:email-challenge-code:v1"
private const val HmacAlgorithm: String = "HmacSHA256"
private const val EmailVerificationCodeSpace: Int = 100_000_000

public enum class EmailPurpose {
    Invite,
    Account,
}

public enum class EmailSendLimitDimension(public val wireName: String) {
    Email("email"),
    Invite("invite"),
    User("user"),
}

public interface EmailDeliveryPort {
    public fun tryReserve(): EmailDeliverySlot?
}

public interface EmailDeliverySlot : AutoCloseable {
    /**
     * Performs at most one SMTP submission attempt after the challenge transaction has committed.
     * Implementations must release the reserved slot only after their blocking worker exits,
     * never early from [close] while [send] is still running.
     */
    public suspend fun send(
        email: String,
        code: String,
        purpose: EmailPurpose,
        expiresAt: Instant,
    ): EmailDelivery
}

public object EmailVerificationPolicy {
    public const val CodeLength: Int = 8
    public const val MacKeyBytes: Int = 32
    public const val TargetDigestBytes: Int = 32
    public const val GenerationSaltBytes: Int = 16
    public const val CodeMacBytes: Int = 32
    public const val MaxAttempts: Int = 5
    public const val MaxSendsPerWindow: Int = 5
    public const val SendWindowSeconds: Long = 3_600L
    public const val CooldownSeconds: Int = 60
    public const val ChallengeTtlSeconds: Long = 600L
    public const val SendIpMaxAttempts: Int = 10
    public const val SendIpWindowMinutes: Long = 10L
    public const val VerifyIpMaxAttempts: Int = 30
    public const val VerifyIpWindowMinutes: Long = 10L
    public const val SendIpBucket: String = "email-code-send"
    public const val VerifyIpBucket: String = "email-code-verify"
}

public data class EmailChallengeScope(
    public val purpose: EmailPurpose,
    public val subjectId: String,
    public val tenantId: TenantId,
)

public sealed class EmailChallenge protected constructor(
    targetDigest: ByteArray,
    generationSalt: ByteArray,
    codeMac: ByteArray,
    public val expiresAt: Instant,
    public val attemptsLeft: Int,
) {
    private val targetDigestBytes: ByteArray = targetDigest.copyOf()
    private val generationSaltBytes: ByteArray = generationSalt.copyOf()
    private val codeMacBytes: ByteArray = codeMac.copyOf()

    init {
        require(targetDigestBytes.size == EmailVerificationPolicy.TargetDigestBytes) {
            "targetDigest must be ${EmailVerificationPolicy.TargetDigestBytes} bytes."
        }
        require(generationSaltBytes.size == EmailVerificationPolicy.GenerationSaltBytes) {
            "generationSalt must be ${EmailVerificationPolicy.GenerationSaltBytes} bytes."
        }
        require(codeMacBytes.size == EmailVerificationPolicy.CodeMacBytes) {
            "codeMac must be ${EmailVerificationPolicy.CodeMacBytes} bytes."
        }
        require(attemptsLeft in 1..EmailVerificationPolicy.MaxAttempts) {
            "attemptsLeft must be in 1..${EmailVerificationPolicy.MaxAttempts}."
        }
    }

    public val targetDigest: ByteArray get() = targetDigestBytes.copyOf()
    public val generationSalt: ByteArray get() = generationSaltBytes.copyOf()
    public val codeMac: ByteArray get() = codeMacBytes.copyOf()

    final override fun toString(): String =
        "${javaClass.simpleName}(expiresAt=$expiresAt, attemptsLeft=$attemptsLeft, secrets=<redacted>)"
}

public class PreparedEmailChallenge(
    targetDigest: ByteArray,
    generationSalt: ByteArray,
    codeMac: ByteArray,
    expiresAt: Instant,
    attemptsLeft: Int = EmailVerificationPolicy.MaxAttempts,
) : EmailChallenge(
    targetDigest = targetDigest,
    generationSalt = generationSalt,
    codeMac = codeMac,
    expiresAt = expiresAt,
    attemptsLeft = attemptsLeft,
)

public class StoredEmailChallenge(
    targetDigest: ByteArray,
    generationSalt: ByteArray,
    codeMac: ByteArray,
    expiresAt: Instant,
    attemptsLeft: Int,
) : EmailChallenge(
    targetDigest = targetDigest,
    generationSalt = generationSalt,
    codeMac = codeMac,
    expiresAt = expiresAt,
    attemptsLeft = attemptsLeft,
)

public enum class EmailChallengeMatch {
    Matched,
    WrongCode,
    TargetMismatch,
}

public sealed interface EmailChallengeIssueOutcome {
    /**
     * Committed in PostgreSQL with connection released. Caller performs at most one SMTP attempt.
     *
     * @property issueMark Monotonic mark taken immediately after the post-lock PostgreSQL clock read.
     */
    public data class Issued(
        public val expiresAt: Instant,
        public val issueMark: TimeMark,
    ) : EmailChallengeIssueOutcome

    /** Subject missing, expired, inactive, fenced, disabled, or password snapshot changed; nothing mutated. */
    public data object SubjectRejected : EmailChallengeIssueOutcome

    /** Either send quota or cooldown exceeded; transaction rolled back with no partial debit. */
    public data object RateLimited : EmailChallengeIssueOutcome
}

public data class AccountEmailState(
    public val email: String?,
    public val verifiedAt: Instant?,
) {
    init {
        require(verifiedAt == null || email != null) {
            "verifiedAt cannot be non-null when email is null."
        }
    }

    override fun toString(): String =
        "AccountEmailState(hasEmail=${email != null}, verified=${verifiedAt != null})"
}

public interface EmailAccountStore {
    /** Returns the active caller's current email and verification timestamp, or null if caller is inactive/mismatched. */
    public suspend fun accountEmail(caller: UserContext): AccountEmailState?

    /**
     * In one transaction: lock tenant (`FOR SHARE`, `deleting_at IS NULL`), lock user (`FOR UPDATE`, matching
     * `user_id`, `tenant_id`, `tenant_role`, `deleting_at IS NULL`, `password_hash`), lock/create both
     * `email_send_limits` rows in PK order `(dimension, key_digest)` (`email` before `user`) using
     * `INSERT ... ON CONFLICT DO UPDATE ... RETURNING`, evaluate cooldown (60s across window resets) and
     * 5-per-hour window against PG `clock_timestamp()` (rolling back both rows on any rejection), compute
     * `expiresAt = clock_timestamp() + 600s`, invoke [prepare] with [EmailPurpose.Account], upsert
     * `email_challenges` on `user_id`, and commit before returning [EmailChallengeIssueOutcome.Issued].
     */
    public suspend fun issueAccountEmailChallenge(
        expected: UserPasswordRecord,
        emailDigest: ByteArray,
        prepare: (EmailChallengeScope, Instant) -> PreparedEmailChallenge,
    ): EmailChallengeIssueOutcome

    /**
     * In one transaction: lock tenant (`FOR SHARE`, `deleting_at IS NULL`), lock user (`FOR UPDATE`, matching
     * [expected] snapshot and active state), lock `email_challenges` for `user_id` (`FOR UPDATE`), verify
     * challenge expiry against PG `clock_timestamp()` and `attempts_left` in `1..5`, then call [verify]:
     * - [EmailChallengeMatch.TargetMismatch]: make no mutation and return `false`.
     * - [EmailChallengeMatch.WrongCode]: decrement `attempts_left` (or delete when `attempts_left == 1`),
     *   commit the transaction without throwing, and return `false`.
     * - [EmailChallengeMatch.Matched]: delete the challenge row, update `users.email = email.value` and
     *   `users.email_verified_at = clock_timestamp()`, recheck `challenge.expiresAt > clock_timestamp()` after
     *   the potentially blocking unique-key write, and commit returning `true`; on unique email conflict
     *   (`users_email_key`) or post-wait expiry, roll back the entire transaction and return `false`.
     */
    public suspend fun confirmAccountEmail(
        expected: UserPasswordRecord,
        email: LoginIdentity.Email,
        verify: (EmailChallengeScope, StoredEmailChallenge) -> EmailChallengeMatch,
    ): Boolean
}

public sealed interface EmailVerificationMode {
    public data object Disabled : EmailVerificationMode

    public class Enabled(
        macKey: ByteArray,
        public val delivery: EmailDeliveryPort,
    ) : EmailVerificationMode {
        internal val macKeyBytes: ByteArray = macKey.copyOf()

        init {
            require(macKeyBytes.size == EmailVerificationPolicy.MacKeyBytes) {
                "Email verification MAC key must be ${EmailVerificationPolicy.MacKeyBytes} bytes."
            }
        }

        override fun toString(): String = "Enabled(macKey=<redacted>)"
    }
}

/**
 * Canonicalizes a single plain ASCII email address safe for storage and SMTP envelope delivery.
 * Rejects control characters, internal whitespace, non-ASCII, display names, and multiple recipients.
 */
public fun parseVerificationEmail(input: String): LoginIdentity.Email? =
    parseLoginIdentity(input) as? LoginIdentity.Email

/** Returns true iff [code] consists of exactly 8 ASCII digits (`0`–`9`), allowing leading zeros. */
public fun isValidEmailVerificationCode(code: String): Boolean =
    code.length == EmailVerificationPolicy.CodeLength && code.all { it in '0'..'9' }

/** Uniformly generates an 8-digit ASCII verification code including leading zeros. */
public fun generateEmailVerificationCode(): String =
    emailCodeRandom.nextInt(EmailVerificationCodeSpace).toString().padStart(EmailVerificationPolicy.CodeLength, '0')

/**
 * Computes the stable 32-byte SHA-256 key digest for `email_send_limits`.
 * Independent of the challenge MAC key so key rotation never clears send quotas.
 */
public fun emailSendLimitKeyDigest(dimension: EmailSendLimitDimension, canonicalKey: String): ByteArray {
    require(canonicalKey.isNotEmpty()) { "Send limit key must not be empty." }
    val payload = lengthPrefixed(
        LimitKeyDomain.toByteArray(Charsets.UTF_8),
        dimension.wireName.toByteArray(Charsets.UTF_8),
        canonicalKey.toByteArray(Charsets.UTF_8),
    )
    return MessageDigest.getInstance("SHA-256").digest(payload)
}

internal fun prepareEmailChallenge(
    macKey: ByteArray,
    scope: EmailChallengeScope,
    email: LoginIdentity.Email,
    code: String,
    expiresAt: Instant,
): PreparedEmailChallenge {
    require(isValidEmailVerificationCode(code)) { "Verification code must be 8 ASCII digits." }
    val salt = ByteArray(EmailVerificationPolicy.GenerationSaltBytes).also(emailCodeRandom::nextBytes)
    val targetDigest = computeTargetDigest(macKey, scope, email)
    val codeMac = computeCodeMac(macKey, scope, email, salt, code)
    return PreparedEmailChallenge(
        targetDigest = targetDigest,
        generationSalt = salt,
        codeMac = codeMac,
        expiresAt = expiresAt,
    )
}

internal fun verifyEmailChallenge(
    macKey: ByteArray,
    expectedPurpose: EmailPurpose,
    scope: EmailChallengeScope,
    email: LoginIdentity.Email,
    code: String,
    stored: StoredEmailChallenge,
): EmailChallengeMatch {
    require(scope.purpose == expectedPurpose) { "Email challenge scope purpose mismatch." }
    val expectedTarget = computeTargetDigest(macKey, scope, email)
    val expectedMac = computeCodeMac(macKey, scope, email, stored.generationSalt, code)
    val targetMatches = MessageDigest.isEqual(expectedTarget, stored.targetDigest)
    val macMatches = MessageDigest.isEqual(expectedMac, stored.codeMac)
    return when {
        !targetMatches -> EmailChallengeMatch.TargetMismatch
        macMatches -> EmailChallengeMatch.Matched
        else -> EmailChallengeMatch.WrongCode
    }
}

private fun computeTargetDigest(
    macKey: ByteArray,
    scope: EmailChallengeScope,
    email: LoginIdentity.Email,
): ByteArray = hmacSha256(
    macKey,
    lengthPrefixed(
        TargetDigestDomain.toByteArray(Charsets.UTF_8),
        scope.purpose.name.toByteArray(Charsets.UTF_8),
        scope.subjectId.toByteArray(Charsets.UTF_8),
        scope.tenantId.value.toByteArray(Charsets.UTF_8),
        email.value.toByteArray(Charsets.UTF_8),
    ),
)

private fun computeCodeMac(
    macKey: ByteArray,
    scope: EmailChallengeScope,
    email: LoginIdentity.Email,
    generationSalt: ByteArray,
    code: String,
): ByteArray = hmacSha256(
    macKey,
    lengthPrefixed(
        CodeMacDomain.toByteArray(Charsets.UTF_8),
        scope.purpose.name.toByteArray(Charsets.UTF_8),
        scope.subjectId.toByteArray(Charsets.UTF_8),
        scope.tenantId.value.toByteArray(Charsets.UTF_8),
        email.value.toByteArray(Charsets.UTF_8),
        generationSalt,
        code.toByteArray(Charsets.UTF_8),
    ),
)

private fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
    val mac = Mac.getInstance(HmacAlgorithm)
    mac.init(SecretKeySpec(key, HmacAlgorithm))
    return mac.doFinal(message)
}

private fun lengthPrefixed(vararg parts: ByteArray): ByteArray {
    var total = 0
    for (part in parts) {
        total = Math.addExact(total, Math.addExact(4, part.size))
    }
    val buffer = ByteBuffer.allocate(total)
    for (part in parts) {
        buffer.putInt(part.size)
        buffer.put(part)
    }
    return buffer.array()
}

internal suspend fun IpAttemptLimiter.requireEmailAttempt(ip: String) {
    val allowed = try {
        tryAcquire(ip)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        throw AuthRejected(AuthReason.IP_ATTEMPT_UNAVAILABLE)
    }
    if (!allowed) throw AuthRejected(AuthReason.RATE_LIMITED)
}

public class EmailVerificationService(
    private val mode: EmailVerificationMode,
    private val accountStore: EmailAccountStore,
    private val auth: AuthService,
    private val sendIpLimiter: IpAttemptLimiter,
    private val verifyIpLimiter: IpAttemptLimiter,
) {
    public val isEnabled: Boolean get() = mode is EmailVerificationMode.Enabled

    /**
     * Returns the signed-in caller's email status and whether verification is enabled on this instance.
     *
     * @throws AuthRejected with [AuthReason.UNAUTHENTICATED] when the caller is no longer active or mismatched.
     */
    public suspend fun accountEmail(caller: UserContext): AccountEmailStatus {
        val state = accountStore.accountEmail(caller) ?: throw AuthRejected(AuthReason.UNAUTHENTICATED)
        return AccountEmailStatus(email = state.email, verifiedAt = state.verifiedAt, enabled = isEnabled)
    }

    /**
     * Verifies the caller's current password outside any DB transaction (releasing hash permits before
     * reserving an SMTP slot or opening the issue transaction), issues a challenge atomically, and
     * performs at most one SMTP submission after commit.
     * Callers should run this on the blocking IO dispatcher because password lookup uses [UserStore.read].
     *
     * @throws AuthRejected with [AuthReason.EMAIL_VERIFICATION_DISABLED] when disabled,
     * [AuthReason.IP_ATTEMPT_UNAVAILABLE] when the send or password IP limiter fails without confirming
     * admission, [AuthReason.RATE_LIMITED] on IP/password/PG send limits, [AuthReason.INVALID_INPUT] on
     * invalid email, [AuthReason.UNAUTHENTICATED] when the caller snapshot is missing/mismatched, or
     * [AuthReason.BUSY] when hash permits or SMTP delivery slots are full.
     */
    public suspend fun sendAccountEmailCode(
        caller: UserContext,
        ip: String,
        request: AccountEmailCodeRequest,
    ): EmailCodeResult {
        requireEnabled()
        acquireSendAttempt(ip)
        val email = parseVerificationEmail(request.email) ?: throw AuthRejected(AuthReason.INVALID_INPUT)
        val account = verifyCurrentPassword(caller, ip, request.password) ?: return EmailCodeResult()
        return issueCode(EmailPurpose.Account, email) { emailDigest, prepare ->
            accountStore.issueAccountEmailChallenge(account, emailDigest, prepare)
        }
    }

    /**
     * Verifies the caller's current password outside any DB transaction and atomically consumes a matching
     * [EmailPurpose.Account] challenge to bind or update the caller's email and `email_verified_at`.
     * Callers should run this on the blocking IO dispatcher because password lookup uses [UserStore.read].
     *
     * @throws AuthRejected with [AuthReason.EMAIL_VERIFICATION_DISABLED] when disabled,
     * [AuthReason.IP_ATTEMPT_UNAVAILABLE] when the verify or password IP limiter fails without confirming
     * admission, [AuthReason.RATE_LIMITED] on IP/password limits, [AuthReason.INVALID_INPUT] on invalid
     * email or code format, [AuthReason.UNAUTHENTICATED] when the caller snapshot is missing/mismatched, or
     * [AuthReason.BUSY] when hash permits are full.
     */
    public suspend fun confirmAccountEmail(
        caller: UserContext,
        ip: String,
        request: ConfirmEmailRequest,
    ): EmailConfirmation {
        val enabled = requireEnabled()
        acquireVerifyAttempt(ip)
        val email = parseVerificationEmail(request.email) ?: throw AuthRejected(AuthReason.INVALID_INPUT)
        if (!isValidEmailVerificationCode(request.code)) throw AuthRejected(AuthReason.INVALID_INPUT)
        val account = verifyCurrentPassword(caller, ip, request.password) ?: return EmailConfirmation.Rejected
        val confirmed = accountStore.confirmAccountEmail(account, email) { scope, stored ->
            verifyEmailChallenge(enabled.macKeyBytes, EmailPurpose.Account, scope, email, request.code, stored)
        }
        return if (confirmed) EmailConfirmation.Verified else EmailConfirmation.Rejected
    }

    internal fun requireEnabled(): EmailVerificationMode.Enabled =
        mode as? EmailVerificationMode.Enabled ?: throw AuthRejected(AuthReason.EMAIL_VERIFICATION_DISABLED)

    internal suspend fun acquireSendAttempt(ip: String) {
        sendIpLimiter.requireEmailAttempt(ip)
    }

    internal suspend fun acquireVerifyAttempt(ip: String) {
        verifyIpLimiter.requireEmailAttempt(ip)
    }

    internal suspend fun issueCode(
        purpose: EmailPurpose,
        email: LoginIdentity.Email,
        issueInStore: suspend (
            emailDigest: ByteArray,
            prepare: (EmailChallengeScope, Instant) -> PreparedEmailChallenge,
        ) -> EmailChallengeIssueOutcome,
    ): EmailCodeResult {
        val enabled = requireEnabled()
        val slot = enabled.delivery.tryReserve() ?: throw AuthRejected(AuthReason.BUSY)
        return slot.use {
            val code = generateEmailVerificationCode()
            val emailDigest = emailSendLimitKeyDigest(EmailSendLimitDimension.Email, email.value)
            val outcome = issueInStore(emailDigest) { scope, expiresAt ->
                require(scope.purpose == purpose) { "Email challenge scope purpose mismatch." }
                prepareEmailChallenge(enabled.macKeyBytes, scope, email, code, expiresAt)
            }
            when (outcome) {
                EmailChallengeIssueOutcome.SubjectRejected -> EmailCodeResult()
                EmailChallengeIssueOutcome.RateLimited -> throw AuthRejected(AuthReason.RATE_LIMITED)
                is EmailChallengeIssueOutcome.Issued -> {
                    val delivery = try {
                        slot.send(email.value, code, purpose, outcome.expiresAt)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        emailVerificationLogger.warn {
                            "Email verification delivery failed unexpectedly after commit (${failure::class.simpleName})."
                        }
                        EmailDelivery.DeliveryUnknown
                    }
                    val cooldownSeconds = EmailVerificationPolicy.CooldownSeconds
                    val cooldownMillis = cooldownSeconds * 1000L
                    val cooldownRemainingMillis = (cooldownMillis - outcome.issueMark.elapsedNow().inWholeMilliseconds)
                        .coerceIn(0L, cooldownMillis)
                        .toInt()
                    EmailCodeResult(
                        delivery = delivery,
                        cooldownSeconds = cooldownSeconds,
                        expiresAt = outcome.expiresAt,
                        cooldownRemainingMillis = cooldownRemainingMillis,
                    )
                }
            }
        }
    }

    internal fun verifyChallenge(
        expectedPurpose: EmailPurpose,
        scope: EmailChallengeScope,
        email: LoginIdentity.Email,
        code: String,
        stored: StoredEmailChallenge,
    ): EmailChallengeMatch {
        val enabled = requireEnabled()
        return verifyEmailChallenge(enabled.macKeyBytes, expectedPurpose, scope, email, code, stored)
    }

    private suspend fun verifyCurrentPassword(
        caller: UserContext,
        ip: String,
        rawPassword: String,
    ): UserPasswordRecord? {
        val password = rawPassword.toCharArray()
        return try {
            auth.verifyPassword(caller, ip, password)
        } finally {
            password.fill('\u0000')
        }
    }
}
