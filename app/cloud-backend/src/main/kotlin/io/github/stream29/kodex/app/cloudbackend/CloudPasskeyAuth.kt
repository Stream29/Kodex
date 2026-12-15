package io.github.stream29.kodex.app.cloudbackend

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
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.rpc.server.credentialFailure
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.net.URI
import java.security.MessageDigest
import java.sql.Connection
import java.util.Base64
import kotlin.time.Duration.Companion.minutes

private val WebAuthnTtl = 5.minutes
private val WebAuthnB64 = Base64.getUrlEncoder().withoutPadding()
private val WebAuthnDecoder = Base64.getUrlDecoder()
private val WebAuthnAlgorithms = listOf(COSEAlgorithmIdentifier.ES256, COSEAlgorithmIdentifier.RS256)
private val WebAuthnTransports = setOf("usb", "nfc", "ble", "smart-card", "hybrid", "internal")

@Serializable
internal data class PasskeyRelyingParty(val origin: String, val id: String) {
    companion object {
        fun from(origin: EffectiveRequestOrigin): PasskeyRelyingParty? {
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
private data class PasskeyRegistration(val owner: String, val label: String)

@Serializable
private data class PasskeyChallenge(
    val rp: PasskeyRelyingParty,
    val adminFingerprint: String,
    val registration: PasskeyRegistration?,
)

private fun AdminPasswordRecord.fingerprint(): String = sha256Hex("$username\u0000$passwordHash")
private fun purpose(owner: String?): String = if (owner == null) "LOGIN" else "REGISTER"

@Serializable
internal data class PasskeyLoginOptions(
    val challenge: String,
    val rpId: String,
    val timeout: Long = WebAuthnTtl.inWholeMilliseconds,
    val userVerification: String = "required",
)

@Serializable
internal data class PasskeyRegistrationOptions(
    val challenge: String,
    val rp: Rp,
    val user: User,
    val pubKeyCredParams: List<Algorithm>,
    val excludeCredentials: List<Descriptor>,
    val timeout: Long = WebAuthnTtl.inWholeMilliseconds,
    val attestation: String = "none",
    val authenticatorSelection: Selection = Selection(),
) {
    @Serializable data class Rp(val id: String, val name: String = "Kodex")
    @Serializable data class User(val id: String, val name: String, val displayName: String = name)
    @Serializable data class Algorithm(val alg: Long, val type: String = "public-key")
    @Serializable data class Descriptor(val id: String, val type: String = "public-key")
    @Serializable data class Selection(
        val residentKey: String = "required",
        val requireResidentKey: Boolean = true,
        val userVerification: String = "required",
    )
}

@Serializable
internal class PasskeyVerifyRequest(val challenge: String, val credential: JsonObject)

internal class CloudPasskeyAuth(
    private val adminStore: CloudAdminStore,
    val store: CloudPasskeyStore,
    private val tokenStore: PostgresDeviceTokenStore,
    backendId: BackendInstanceId,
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
    // A stable, backend-specific opaque user handle. No user key is added to application records.
    private val userHandle = MessageDigest.getInstance("SHA-256")
        .digest("kodex:webauthn:admin:${backendId.value}".encodeToByteArray())

    // The existing admin row lock also serializes admission across replicas.
    private fun issue(admin: AdminPasswordRecord, rp: PasskeyRelyingParty, registration: PasskeyRegistration?): String? =
        adminStore.issueIfUnchanged(admin) {
            exec("DELETE FROM cloud_passkey_challenges WHERE expires_at <= statement_timestamp()")
            val id = randomUrlSafeToken(32)
            (connection.connection as Connection).prepareStatement(
                """INSERT INTO cloud_passkey_challenges (challenge, purpose, payload_json, expires_at)
                   SELECT ?, ?, ?, statement_timestamp() + interval '${WebAuthnTtl.inWholeSeconds} seconds'
                   WHERE (SELECT count(*) FROM cloud_passkey_challenges) < ?""",
            ).use {
                it.setString(1, id)
                it.setString(2, purpose(registration?.owner))
                it.setString(3, WireJson.encodeToString(PasskeyChallenge(rp, admin.fingerprint(), registration)))
                it.setInt(4, challengeCapacity)
                if (it.executeUpdate() == 1) id else null
            }
        }

    // Verify signatures outside the lock. A rejected binding throws so the DELETE rolls back.
    private fun JdbcTransaction.consume(
        id: String, rp: PasskeyRelyingParty, admin: AdminPasswordRecord, owner: String?,
    ): PasskeyChallenge {
        val challenge = (connection.connection as Connection).prepareStatement(
            """DELETE FROM cloud_passkey_challenges
               WHERE challenge = ? AND purpose = ? AND expires_at > statement_timestamp() RETURNING payload_json""",
        ).use {
            it.setString(1, id)
            it.setString(2, purpose(owner))
            it.executeQuery().use { row ->
                if (!row.next()) rejectPasskey("Passkey challenge is no longer current.")
                WireJson.decodeFromString<PasskeyChallenge>(row.getString(1))
            }
        }
        if (challenge.rp != rp || challenge.registration?.owner != owner || challenge.adminFingerprint != admin.fingerprint()) {
            rejectPasskey("Passkey challenge is not current for this origin, owner and administrator.")
        }
        return challenge
    }

    fun loginOptions(rp: PasskeyRelyingParty): PasskeyLoginOptions? {
        val admin = adminStore.read() ?: return null
        return issue(admin, rp, null)?.let { PasskeyLoginOptions(it, rp.id) }
    }

    fun registerOptions(rp: PasskeyRelyingParty, owner: String, label: String): PasskeyRegistrationOptions? {
        val admin = adminStore.read() ?: return null
        val existing = store.list()
        if (existing.size >= MaxPasskeys) return null
        val challenge = issue(admin, rp, PasskeyRegistration(owner, label)) ?: return null
        return PasskeyRegistrationOptions(
            challenge,
            PasskeyRegistrationOptions.Rp(rp.id),
            PasskeyRegistrationOptions.User(WebAuthnB64.encodeToString(userHandle), admin.username),
            WebAuthnAlgorithms.map { PasskeyRegistrationOptions.Algorithm(it.value) },
            existing.map { PasskeyRegistrationOptions.Descriptor(it.id) },
        )
    }

    fun register(rp: PasskeyRelyingParty, owner: String, request: PasskeyVerifyRequest): PasskeyInfo? {
        val admin = adminStore.read() ?: return null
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
        return adminStore.issueIfUnchanged(admin) {
            val registration = checkNotNull(consume(request.challenge, rp, admin, owner).registration)
            store.insert(
                this, WebAuthnB64.encodeToString(expectedId), registration.label, encoded, authenticator.signCount,
                transports, credential.aaguid.value?.toString(),
            )
        }
    }

    fun login(rp: PasskeyRelyingParty, request: PasskeyVerifyRequest, ttlSeconds: Long): String? {
        val id = request.credential.validCredentialId() ?: rejectPasskey("Invalid credential ID, rawId, or credential type.")
        val admin = adminStore.read() ?: return null
        val saved = store.get(WebAuthnB64.encodeToString(id)) ?: return null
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
        if (data.userHandle?.let { MessageDigest.isEqual(it, userHandle) } != true) rejectPasskey("User handle mismatch.")
        val count = data.authenticatorData?.signCount ?: rejectPasskey("Missing authenticator signature counter.")
        return adminStore.issueIfUnchanged(admin) {
            consume(request.challenge, rp, admin, null)
            if (!store.advanceCounter(this, saved, count)) return@issueIfUnchanged null
            tokenStore.insertBrowserSession(this, null, BrowserAuthMethod.Passkey, ttlSeconds)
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

internal class PasskeyRejected(message: String, cause: Throwable? = null) : Exception(message, cause)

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
