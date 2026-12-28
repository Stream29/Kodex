package io.github.stream29.kodex.auth

import com.webauthn4j.WebAuthnManager
import com.webauthn4j.converter.exception.DataConversionException
import com.webauthn4j.converter.jackson.deserializer.cbor.COSEKeyEnvelope
import com.webauthn4j.converter.util.ObjectConverter
import com.webauthn4j.credential.CredentialRecordImpl
import com.webauthn4j.data.AuthenticationParameters
import com.webauthn4j.data.PublicKeyCredentialParameters
import com.webauthn4j.data.PublicKeyCredentialType
import com.webauthn4j.data.RegistrationParameters
import com.webauthn4j.data.attestation.authenticator.AAGUID
import com.webauthn4j.data.attestation.authenticator.AttestedCredentialData
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier
import com.webauthn4j.data.client.Origin
import com.webauthn4j.data.client.challenge.DefaultChallenge
import com.webauthn4j.server.ServerProperty
import com.webauthn4j.verifier.attestation.statement.none.NoneAttestationStatementVerifier
import com.webauthn4j.verifier.attestation.trustworthiness.certpath.NullCertPathTrustworthinessVerifier
import com.webauthn4j.verifier.attestation.trustworthiness.self.NullSelfAttestationTrustworthinessVerifier
import com.webauthn4j.verifier.exception.VerificationException
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private val WebAuthnTtl = 5.minutes
private val WebAuthnB64 = Base64.getUrlEncoder().withoutPadding()
private val WebAuthnDecoder = Base64.getUrlDecoder()
private val WebAuthnAlgorithms = listOf(COSEAlgorithmIdentifier.ES256, COSEAlgorithmIdentifier.RS256)
private val WebAuthnTransports = setOf("usb", "nfc", "ble", "smart-card", "hybrid", "internal")

@Serializable
public data class PasskeyInfo(
    @SerialName("credential_id") public val id: String,
    public val label: String,
    @SerialName("created_at") public val createdAt: Instant,
    @SerialName("last_used_at") public val lastUsedAt: Instant?,
)

public class CloudPasskeyRecord(
    public val userId: UserId,
    public val userHandle: ByteArray,
    public val info: PasskeyInfo,
    public val publicKeyCose: ByteArray,
    public val count: Long,
    public val transports: List<String>,
    public val aaguid: String?,
)

@Serializable
public data class PasskeyRelyingParty(public val origin: String, public val id: String) {
    public companion object {
        public fun from(origin: EffectiveRequestOrigin): PasskeyRelyingParty? {
            val url = try {
                URI(origin.origin)
            } catch (_: java.net.URISyntaxException) {
                return null
            }
            val host = url.host?.lowercase() ?: return null
            // Browser WebAuthn requires a secure context and a domain RP ID. localhost is the
            // browser's development exception; do not offer passkeys for IP literals.
            if ((!origin.isSecure && host != "localhost") || parseIpLiteralBytesOrNull(host) != null) return null
            val port = url.port.takeUnless { it == (if (origin.isSecure) 443 else 80) } ?: -1
            val canonical = URI(url.scheme, null, host, port, null, null, null).toString()
            return PasskeyRelyingParty(canonical, host)
        }
    }
}

@Serializable
public data class PasskeyRegistration(public val userId: UserId, public val label: String, public val fingerprint: String)

@Serializable
public data class PasskeyChallenge(
    public val rp: PasskeyRelyingParty,
    public val registration: PasskeyRegistration?,
)

@Serializable
public data class PasskeyLoginOptions(
    public val challenge: String,
    public val rpId: String,
    public val allowCredentials: List<PasskeyRegistrationOptions.Descriptor>,
    public val timeout: Long = WebAuthnTtl.inWholeMilliseconds,
    public val userVerification: String = "required",
)

@Serializable
public data class PasskeyRegistrationOptions(
    public val challenge: String,
    public val rp: Rp,
    public val user: User,
    public val pubKeyCredParams: List<Algorithm>,
    public val excludeCredentials: List<Descriptor>,
    public val timeout: Long = WebAuthnTtl.inWholeMilliseconds,
    public val attestation: String = "none",
    public val authenticatorSelection: Selection = Selection(),
) {
    @Serializable public data class Rp(public val id: String, public val name: String = "Kodex")
    @Serializable public data class User(public val id: String, public val name: String, public val displayName: String)
    @Serializable public data class Algorithm(public val alg: Long, public val type: String = "public-key")
    @Serializable public data class Descriptor(public val id: String, public val type: String = "public-key")
    @Serializable public data class Selection(
        public val residentKey: String = "required",
        public val requireResidentKey: Boolean = true,
        public val userVerification: String = "required",
    )
}

@Serializable
public class PasskeyVerifyRequest(public val challenge: String, public val credential: JsonObject)

public data class PasskeyUserIdentity(public val username: String, public val displayName: String)

public interface PasskeyStore {
    public fun get(id: String): CloudPasskeyRecord?
    public fun list(userId: UserId): List<PasskeyInfo>
    public fun delete(userId: UserId, id: String): Boolean
    public fun userIdentity(transaction: AuthTransaction): PasskeyUserIdentity?
    public fun insert(
        transaction: AuthTransaction, id: String, label: String, cose: ByteArray, count: Long,
        transports: List<String>, aaguid: String?, userHandle: ByteArray,
    ): PasskeyInfo?
    public fun advanceCounter(transaction: AuthTransaction, previous: CloudPasskeyRecord, next: Long): Boolean
    public fun issueChallenge(
        tx: AuthTransaction?, id: String, challenge: PasskeyChallenge, ttlSeconds: Long, capacity: Int,
    ): String?
    public fun consumeChallenge(tx: AuthTransaction, id: String, owner: UserId?): PasskeyChallenge?
}

internal class PasskeyVerifier(
    private val backendId: String,
    private val users: UserStore,
    private val store: PasskeyStore,
    private val tokenStore: AuthTokenStore,
    private val challengeCapacity: Int = 2048,
) {
    private val converter = ObjectConverter()
    private val verifier = WebAuthnManager(
        listOf(NoneAttestationStatementVerifier()),
        NullCertPathTrustworthinessVerifier(),
        NullSelfAttestationTrustworthinessVerifier(),
        emptyList(),
        emptyList(),
        converter,
    )
    private val publicKeyParameters = WebAuthnAlgorithms.map {
        PublicKeyCredentialParameters(PublicKeyCredentialType.PUBLIC_KEY, it)
    }
    private fun userHandle(id: UserId): ByteArray = MessageDigest.getInstance("SHA-256")
        .digest("kodex:webauthn:user:$backendId\u0000${id.value}".encodeToByteArray())

    private fun issue(tx: AuthTransaction?, rp: PasskeyRelyingParty, registration: PasskeyRegistration?): String? =
        store.issueChallenge(tx, randomUrlSafeToken(32), PasskeyChallenge(rp, registration),
            WebAuthnTtl.inWholeSeconds, challengeCapacity)

    // Signature verification runs outside the lock. A rejected binding rolls the deletion back.
    private fun AuthTransaction.consume(
        id: String, rp: PasskeyRelyingParty, account: UserPasswordRecord?,
    ): PasskeyChallenge {
        val owner = account?.user?.userId
        val challenge = store.consumeChallenge(this, id, owner)
            ?: rejectPasskey("Passkey challenge is no longer current.")
        if (challenge.rp != rp || challenge.registration?.userId != owner ||
            challenge.registration?.fingerprint != account?.let { sha256Hex(it.passwordHash) }) {
            rejectPasskey("Passkey challenge is not current for this origin and user.")
        }
        return challenge
    }

    public fun loginOptions(rp: PasskeyRelyingParty): PasskeyLoginOptions? {
        return issue(null, rp, null)?.let { PasskeyLoginOptions(it, rp.id, emptyList()) }
    }

    public fun registerOptions(rp: PasskeyRelyingParty, caller: UserContext, label: String): PasskeyRegistrationOptions? {
        val account = users.read(caller.userId)?.takeIf { it.user == caller } ?: return null
        val (challenge, identity) = users.issueIfUnchanged(account) {
            val identity = store.userIdentity(this) ?: return@issueIfUnchanged null
            val challenge = issue(this, rp, PasskeyRegistration(caller.userId, label, sha256Hex(account.passwordHash)))
                ?: return@issueIfUnchanged null
            challenge to identity
        } ?: return null
        return PasskeyRegistrationOptions(
            challenge,
            PasskeyRegistrationOptions.Rp(rp.id),
            PasskeyRegistrationOptions.User(
                WebAuthnB64.encodeToString(userHandle(caller.userId)),
                identity.username,
                identity.displayName,
            ),
            WebAuthnAlgorithms.map { PasskeyRegistrationOptions.Algorithm(it.value) },
            store.list(caller.userId).map { PasskeyRegistrationOptions.Descriptor(it.id) },
        )
    }

    public fun register(rp: PasskeyRelyingParty, caller: UserContext, request: PasskeyVerifyRequest): PasskeyInfo? {
        val account = users.read(caller.userId)?.takeIf { it.user == caller } ?: return null
        val expectedId = request.credential.validCredentialId() ?: rejectPasskey("Invalid credential ID, rawId, or credential type.")
        val data = verifyCredential {
            verifier.verifyRegistrationResponseJSON(
                request.credential.toString(),
                RegistrationParameters(rp.serverProperty(request.challenge), publicKeyParameters, true, true),
            )
        }
        if (data.collectedClientData?.crossOrigin != false) rejectPasskey("Cross-origin registration is not allowed.")
        val authenticator = data.attestationObject?.authenticatorData ?: rejectPasskey("Missing authenticator data.")
        val credential = authenticator.attestedCredentialData ?: rejectPasskey("Missing attested credential data.")
        val cose = credential.coseKey
        if (!MessageDigest.isEqual(expectedId, credential.credentialId)) rejectPasskey("Attested credential ID mismatch.")
        if (!cose.hasPublicKey() || cose.hasPrivateKey()) rejectPasskey("Attestation must contain only a public key.")
        val transports = data.transports.orEmpty().map { it.value }.filter { it in WebAuthnTransports }.distinct()
        val encoded = converter.cborMapper.writeValueAsBytes(cose)
        return users.issueIfUnchanged(account) {
            val registration = checkNotNull(consume(request.challenge, rp, account).registration)
            store.insert(
                this, WebAuthnB64.encodeToString(expectedId), registration.label, encoded, authenticator.signCount,
                transports, credential.aaguid.value?.toString(), userHandle(caller.userId),
            )
        }
    }

    public fun login(rp: PasskeyRelyingParty, request: PasskeyVerifyRequest, ttlSeconds: Long): String? {
        val id = request.credential.validCredentialId() ?: rejectPasskey("Invalid credential ID, rawId, or credential type.")
        val saved = store.get(WebAuthnB64.encodeToString(id)) ?: return null
        val account = users.read(saved.userId) ?: return null
        val publicKey = converter.cborMapper.readValue(saved.publicKeyCose, COSEKeyEnvelope::class.java)?.coseKey ?: return null
        val credentialRecord = CredentialRecordImpl(
            null, true, null, null, saved.count, AttestedCredentialData(AAGUID(saved.aaguid), id, publicKey),
            null, null, null, null,
        )
        val data = verifyCredential {
            verifier.verifyAuthenticationResponseJSON(
                request.credential.toString(),
                AuthenticationParameters(rp.serverProperty(request.challenge), credentialRecord, listOf(id), true, true),
            )
        }
        if (data.collectedClientData?.crossOrigin != false) rejectPasskey("Cross-origin authentication is not allowed.")
        if (data.userHandle?.let { MessageDigest.isEqual(it, saved.userHandle) } != true) rejectPasskey("User handle mismatch.")
        val count = data.authenticatorData?.signCount ?: rejectPasskey("Missing authenticator signature counter.")
        return users.issueIfUnchanged(account) {
            consume(request.challenge, rp, null)
            if (!store.advanceCounter(this, saved, count)) return@issueIfUnchanged null
            tokenStore.issueSession(this, BrowserAuthMethod.Passkey, ttlSeconds)
        }
    }
}

private fun PasskeyRelyingParty.serverProperty(challenge: String): ServerProperty =
    ServerProperty.builder().origin(Origin.create(origin)).rpId(id).challenge(DefaultChallenge(challenge)).build()

private fun JsonObject.validCredentialId(): ByteArray? {
    if ((get("type") as? JsonPrimitive)?.contentOrNull != "public-key") return null
    val raw = (get("rawId") as? JsonPrimitive)?.contentOrNull ?: return null
    if (raw.length !in 1..1366 || raw.any { !it.isLetterOrDigit() && it != '-' && it != '_' }) return null
    if ((get("id") as? JsonPrimitive)?.contentOrNull != raw) return null
    return try {
        WebAuthnDecoder.decode(raw).takeIf { WebAuthnB64.encodeToString(it) == raw }
    } catch (_: IllegalArgumentException) {
        null
    }
}

public class PasskeyRejected(message: String, cause: Throwable? = null) : Exception(message, cause)

private fun rejectPasskey(reason: String): Nothing = throw PasskeyRejected(reason)

private inline fun <T> verifyCredential(action: () -> T): T = try {
    action()
} catch (failure: VerificationException) {
    throw PasskeyRejected("WebAuthn verification failed", credentialFailure("Verifying credential", failure))
} catch (failure: DataConversionException) {
    throw PasskeyRejected("WebAuthn credential decoding failed", credentialFailure("Decoding credential", failure))
} catch (failure: IllegalArgumentException) {
    throw PasskeyRejected("Invalid WebAuthn credential", credentialFailure("Parsing credential", failure))
}
