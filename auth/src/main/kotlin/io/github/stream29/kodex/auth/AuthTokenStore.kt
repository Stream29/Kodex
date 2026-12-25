package io.github.stream29.kodex.auth

import io.github.stream29.kodex.backend.http.DeviceTokenRecord
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.backend.http.IssuedDeviceToken
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat
import kotlin.time.Instant

/** Only issued while the active user row is locked. */
public interface AuthTransaction {
    public val user: UserContext
}

public sealed interface VerifiedDeviceToken {
    public val record: DeviceTokenRecord
    public data class Personal(override val record: DeviceTokenRecord, public val user: UserContext) : VerifiedDeviceToken {
        init { require(record.isFrontend && record.boundEnvironmentId == null) }
    }
    public data class Environment(override val record: DeviceTokenRecord, public val owner: ResourceOwner) : VerifiedDeviceToken {
        init { require(record.isEnvironmentAgent && record.boundEnvironmentId != null && owner != ResourceOwner.Platform) }
    }
}

public interface AuthTokenStore {
    public fun issueToken(
        tx: AuthTransaction, target: DeviceTokenTarget, scope: ResourceScope? = null, expiresAt: Instant? = null,
        registration: DeviceRegistration? = null,
    ): IssuedDeviceToken?
    public fun issueSession(tx: AuthTransaction, method: BrowserAuthMethod, ttlSeconds: Long): String
    public fun listTokens(caller: UserContext): List<DeviceTokenRecord>
    public fun revokeToken(caller: UserContext, tokenId: String): Boolean
    public fun lookupToken(hash: String): VerifiedDeviceToken?
    public fun lookupBrowserSession(hash: String): VerifiedBrowserSession?
    public fun revokeBrowserSession(sessionId: String): Boolean
}

public fun AuthTokenStore.readToken(raw: String): VerifiedDeviceToken? =
    if (raw.isBlank()) null else lookupToken(sha256Hex(raw))

public fun AuthTokenStore.verifyDeviceToken(raw: String): VerifiedDeviceToken? =
    readToken(raw)?.takeIf { it.record.revokedAt == null }

public fun AuthTokenStore.verifyBrowserSession(id: String): VerifiedBrowserSession? =
    if (id.isBlank()) null else lookupBrowserSession(sha256Hex(id))

public fun DeviceTokenRecord.acceptsBrowserSession(now: Instant): Boolean =
    revokedAt == null && expiresAt?.let { it <= now } != true && isFrontend

public fun issueDeviceToken(target: DeviceTokenTarget, now: Instant, expiresAt: Instant?): IssuedDeviceToken {
    val id = "tok_${HexFormatter.formatHex(TokenRandom.generateBytes(12))}"
    val record = target.record(id, now, expiresAt)
    return IssuedDeviceToken(record, "kdx_${randomUrlSafeToken(32)}")
}

private val TokenRandom = SecureRandom()
private val HexFormatter = HexFormat.of()
private val UrlSafeBase64 = Base64.getUrlEncoder().withoutPadding()

public enum class BrowserAuthMethod(public val wireName: String) {
    DeviceToken("device_token"),
    Password("password"),
    Passkey("passkey"),
}

public data class VerifiedBrowserSession(
    public val user: UserContext,
    public val method: BrowserAuthMethod,
    public val token: DeviceTokenRecord?,
    public val expiresAt: Instant,
)

public fun sha256Hex(input: String): String =
    HexFormatter.formatHex(MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)))

public fun constantTimeEquals(a: String, b: String): Boolean =
    MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

private fun SecureRandom.generateBytes(size: Int): ByteArray = ByteArray(size).also { nextBytes(it) }

public fun randomUrlSafeToken(byteCount: Int): String = UrlSafeBase64.encodeToString(TokenRandom.generateBytes(byteCount))
