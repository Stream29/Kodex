package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.identity.ResourceScope
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** The two durable device roles. Scoped agent-shell credentials are never issued or listed here. */
@Serializable
public enum class AccessDeviceRole { Frontend, Agent }

/** Metadata only: bearer token plaintext and hashes are never returned by listing APIs. */
@Serializable
public data class AccessDeviceToken(
    public val id: String,
    public val label: String,
    public val role: AccessDeviceRole,
    public val environmentId: String?,
    public val createdAt: Instant,
    public val expiresAt: Instant?,
    public val revokedAt: Instant?,
)

@Serializable
public data class CreateAccessDeviceToken(
    public val label: String,
    public val role: AccessDeviceRole,
    public val environmentId: String? = null,
    public val expiresInDays: Int? = null,
    public val scope: ResourceScope? = null,
)

/** Returned only to the caller of a successful creation. */
@Serializable
public class IssuedAccessDeviceToken(public val metadata: AccessDeviceToken, public val token: String) {
    override fun toString(): String = "IssuedAccessDeviceToken(metadata=$metadata, token=<redacted>)"
}

@Serializable
public data class AccessPasskey(
    public val id: String,
    public val label: String,
    public val createdAt: Instant,
    public val lastUsedAt: Instant?,
)

@Serializable
public class ChangeAccessPassword(public val currentPassword: String, public val newPassword: String) {
    override fun toString(): String = "ChangeAccessPassword(currentPassword=<redacted>, newPassword=<redacted>)"
}

@Serializable
public class CliPasswordLoginRequest(
    public val login: String,
    public val password: String,
    public val role: String,
    public val label: String,
    @SerialName("environment_id") public val environmentId: String? = null,
    public val scope: ResourceScope? = null,
) {
    override fun toString(): String = "CliPasswordLoginRequest(redacted)"
}

@Serializable
public enum class AccessPasswordChangeResult { Changed, WrongPassword, InvalidNewPassword, RateLimited, Uninitialized }

/** Request to send an email verification code for binding or changing the signed-in account's email. */
@Serializable
public class AccountEmailCodeRequest(
    public val email: String,
    public val password: String,
) {
    init {
        require(email.isNotBlank()) { "An email address must not be blank." }
    }

    override fun toString(): String = "AccountEmailCodeRequest(redacted)"
}

/** Request to verify a code and bind or change the signed-in account's email address. */
@Serializable
public class ConfirmEmailRequest(
    public val email: String,
    public val password: String,
    public val code: String,
) {
    init {
        require(email.isNotBlank()) { "An email address must not be blank." }
        require(code.isNotBlank()) { "A verification code must not be blank." }
    }

    override fun toString(): String = "ConfirmEmailRequest(redacted)"
}

/**
 * Signed-in operator's current email verification state. Never expose this to other members or public previews.
 *
 * @property email Current canonical email address, or null when no email is bound.
 * @property verifiedAt Timestamp when [email] was verified, or null when [email] is null or unverified.
 */
@Serializable
public data class AccountEmailStatus(
    public val email: String?,
    public val verifiedAt: Instant?,
    public val enabled: Boolean,
) {
    init {
        if (email != null) {
            require((parseLoginIdentity(email) as? LoginIdentity.Email)?.value == email) {
                "Account email must be a canonical email address."
            }
        } else {
            require(verifiedAt == null) {
                "A verified timestamp requires a bound email address."
            }
        }
    }

    override fun toString(): String =
        "AccountEmailStatus(email=${if (email == null) "null" else "<redacted>"}, verifiedAt=$verifiedAt, enabled=$enabled)"
}

/** Outcome of the single best-effort SMTP submission attempt after committing a challenge. */
@Serializable
public enum class EmailDelivery {
    Submitted,
    DeliveryRejected,
    DeliveryUnknown,
}

/**
 * Result of requesting an email verification code.
 *
 * @property delivery Outcome of the single SMTP attempt when a challenge was committed, or null when rejected.
 * @property cooldownSeconds Cooldown window in seconds after issuance, or null when rejected.
 * @property expiresAt Challenge expiration timestamp after issuance, or null when rejected.
 * @property status Wire status discriminator: `"Rejected"` when [delivery] is null, or `delivery.name` otherwise.
 * @property cooldownRemainingMillis Remaining cooldown duration in milliseconds when the issued receipt is
 * assembled, required in `0..cooldownSeconds * 1000` (compared as [Long]) when issued, or null (omitted on wire)
 * when rejected.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class EmailCodeResult(
    public val delivery: EmailDelivery? = null,
    public val cooldownSeconds: Int? = null,
    public val expiresAt: Instant? = null,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    public val status: String = delivery?.name ?: "Rejected",
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val cooldownRemainingMillis: Int? = null,
) {
    init {
        if (delivery == null) {
            require(cooldownSeconds == null && expiresAt == null && cooldownRemainingMillis == null) {
                "Rejected email code results must not include cooldownSeconds, expiresAt, or cooldownRemainingMillis."
            }
            require(status == "Rejected") {
                "Rejected email code results must have status 'Rejected'."
            }
        } else {
            require(cooldownSeconds != null && cooldownSeconds > 0 && expiresAt != null) {
                "Issued email code results must include positive cooldownSeconds and expiresAt."
            }
            require(
                cooldownRemainingMillis != null &&
                    cooldownRemainingMillis.toLong() in 0L..(cooldownSeconds.toLong() * 1000L),
            ) {
                "Issued email code results must include cooldownRemainingMillis within 0..cooldownSeconds * 1000."
            }
            require(status == delivery.name) {
                "Issued email code results must have status matching delivery."
            }
        }
    }
}

/** Outcome of confirming a verification code for the signed-in account's email address. */
@Serializable
public enum class EmailConfirmation {
    Verified,
    Rejected,
}
