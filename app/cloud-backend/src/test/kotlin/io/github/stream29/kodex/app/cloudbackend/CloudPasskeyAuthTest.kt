package io.github.stream29.kodex.app.cloudbackend

import com.webauthn4j.converter.util.ObjectConverter
import com.webauthn4j.data.attestation.authenticator.EC2COSEKey
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

val passkeyAuthUnitTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("challenge expiry, cross-origin and registration owner separation, and single-use consumption") {
        val rp = PasskeyRelyingParty("https://macbook-pro:8443", "macbook-pro")
        val elsewhere = rp.copy(origin = "https://macbook-pro:9000")
        var now = 0L
        val challenges = PasskeyChallenges(capacity = 1, nanoTime = { now })
        val challenge = PasskeyChallenge(rp, PasskeyRegistration("browser", "Label", AdminPasswordRecord("admin", "hash")))
        val first = assertNotNull(challenges.issue(challenge))
        assertNull(challenges.issue(challenge))
        assertNull(challenges.take(first, elsewhere, "browser"))
        assertNull(challenges.take(first, rp, null))
        assertEquals(challenge, challenges.take(first, rp, "browser"))
        assertNull(challenges.take(first, rp, "browser"))
        val second = assertNotNull(challenges.issue(challenge))
        now += 5.minutes.inWholeNanoseconds
        assertNull(challenges.take(second, rp, "browser"))
        assertNotNull(challenges.issue(challenge))
    }

}

val cloudPasskeyAuthTest by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    test("HTTP WebAuthn registers a public key, verifies real assertions, and rejects replay, cross-origin and counter rollback") {
        withIsolatedAuthDatabase(adminPool()) { db ->
            withContext(Dispatchers.IO) {
            val rp = PasskeyRelyingParty("https://macbook-pro:8443", "macbook-pro")
            val admin = CloudAdminStore(db)
            assertTrue(admin.initialize("admin", AdminPasswordHash.hash("realistic admin password".toCharArray())))
            val tokens = PostgresDeviceTokenStore(db)
            val operator = tokens.createToken("test operator")
            val backendId = BackendInstanceId("passkey-test")
            val store = CloudPasskeyStore(db)
            val auth = CloudPasskeyAuth(admin, store, tokens, backendId)
            val registry = AgentCliCredentialRegistry()
            val agent = registry.issue(AgentCliHostKey(AgentId(1), "inv", EnvironmentId("node"), ConnectionGeneration(1)))
            testApplication {
                application {
                    installCloudJsonAndStatusPages()
                    routing {
                        installCloudPasskeyRoutes(
                            TestBusinessProtocolVersion,
                            CloudBackendServerConfig(publicBaseUrl = rp.origin, insecureHttp = true),
                            TrustedProxyAllowlist(emptyList()), db, tokens, registry, auth, backendId,
                        )
                    }
                }

                suspend fun send(
                    path: String,
                    body: String? = null,
                    token: String? = null,
                    httpOrigin: String = rp.origin,
                    method: HttpMethod = HttpMethod.Post,
                ) = client.request("/auth/$path") {
                    this.method = method
                    header(HttpHeaders.Origin, httpOrigin)
                    if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
                    if (body != null) {
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                }

                for (path in listOf("login/options", "login/verify", "register/options", "register/verify")) {
                    assertEquals(HttpStatusCode.Forbidden, send("passkey/$path", token = agent.plaintextToken).status)
                }
                assertEquals(HttpStatusCode.Forbidden, send("passkeys", token = agent.plaintextToken, method = HttpMethod.Get).status)
                assertEquals(HttpStatusCode.Forbidden, send("passkeys/id", token = agent.plaintextToken, method = HttpMethod.Delete).status)
                assertEquals(HttpStatusCode.Forbidden, send("passkey/login/options", httpOrigin = "https://unrelated.test").status)

                val options = send("passkey/register/options", """{"label":"Virtual authenticator"}""", operator.plaintextToken)
                assertEquals(HttpStatusCode.OK, options.status)
                val creation = WireJson.decodeFromString<PasskeyRegistrationOptions>(options.bodyAsText())
                assertEquals(rp.id, creation.rp.id)
                val authenticator = VirtualPasskey(rp, creation.user.id)
                val registration = WireJson.encodeToString(authenticator.register(creation.challenge))
                val registered = send("passkey/register/verify", registration, operator.plaintextToken)
                assertEquals(HttpStatusCode.Created, registered.status)
                assertEquals("Virtual authenticator", store.list().single().label)
                assertEquals(HttpStatusCode.BadRequest, send("passkey/register/verify", registration, operator.plaintextToken).status)

                suspend fun challenge(): String {
                    val optionsReply = send("passkey/login/options")
                    assertEquals(HttpStatusCode.OK, optionsReply.status)
                    return WireJson.decodeFromString<PasskeyLoginOptions>(optionsReply.bodyAsText()).challenge
                }

                val first = challenge()
                val firstLogin = WireJson.encodeToString(authenticator.assert(first, 8))
                val login = send("passkey/login/verify", firstLogin)
                assertEquals(HttpStatusCode.OK, login.status)
                val cookie = assertNotNull(login.headers[HttpHeaders.SetCookie]).substringBefore(';').substringAfter('=')
                assertEquals(BrowserAuthMethod.Passkey, tokens.verifyBrowserSession(cookie)?.method)
                assertEquals(HttpStatusCode.Unauthorized, send("passkey/login/verify", firstLogin).status)
                val wrongOrigin = authenticator.assert(challenge(), 9, clientOrigin = "https://unrelated.test")
                assertEquals(HttpStatusCode.Unauthorized, send("passkey/login/verify", WireJson.encodeToString(wrongOrigin)).status)
                val rollback = authenticator.assert(challenge(), 7)
                assertEquals(HttpStatusCode.Unauthorized, send("passkey/login/verify", WireJson.encodeToString(rollback)).status)
                assertEquals(8L, store.get(authenticator.id)?.count)
                val next = authenticator.assert(challenge(), 9)
                assertEquals(HttpStatusCode.OK, send("passkey/login/verify", WireJson.encodeToString(next)).status)
                assertEquals(9L, store.get(authenticator.id)?.count)
                assertEquals(
                    HttpStatusCode.NoContent,
                    send("passkeys/${authenticator.id}", token = operator.plaintextToken, method = HttpMethod.Delete).status,
                )
                assertTrue(store.list().isEmpty())
            }
            }
        }
    }
}

private class VirtualPasskey(private val rp: PasskeyRelyingParty, private val userHandle: String) {
    private val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val rawId = "virtual-passkey-credential".encodeToByteArray()
    val id = b64(rawId)

    fun register(challenge: String): PasskeyVerifyRequest {
        val converter = ObjectConverter().cborMapper
        val cose = converter.writeValueAsBytes(EC2COSEKey.create(key.public as ECPublicKey, COSEAlgorithmIdentifier.ES256))
        val tail = ByteBuffer.allocate(16 + 2 + rawId.size + cose.size)
            .put(ByteArray(16)).putShort(rawId.size.toShort()).put(rawId).put(cose).array()
        val attestation = converter.writeValueAsBytes(
            mapOf("fmt" to "none", "attStmt" to emptyMap<String, String>(), "authData" to (authData(0x45, 0) + tail)),
        )
        return PasskeyVerifyRequest(challenge, credential {
            put("clientDataJSON", b64(clientData("webauthn.create", challenge, rp.origin)))
            put("attestationObject", b64(attestation))
            put("transports", WireJson.parseToJsonElement("""["internal"]"""))
        })
    }

    fun assert(challenge: String, counter: Int, clientOrigin: String = rp.origin): PasskeyVerifyRequest {
        val clientData = clientData("webauthn.get", challenge, clientOrigin)
        val authData = authData(0x05, counter)
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(key.private)
            update(authData)
            update(sha256(clientData))
        }.sign()
        return PasskeyVerifyRequest(challenge, credential {
            put("clientDataJSON", b64(clientData))
            put("authenticatorData", b64(authData))
            put("signature", b64(signature))
            put("userHandle", userHandle)
        })
    }

    private fun authData(flags: Byte, counter: Int): ByteArray =
        ByteBuffer.allocate(37).put(sha256(rp.id.encodeToByteArray())).put(flags).putInt(counter).array()

    private fun clientData(type: String, challenge: String, origin: String): ByteArray = buildJsonObject {
        put("type", type)
        put("challenge", challenge)
        put("origin", origin)
        put("crossOrigin", false)
    }.toString().encodeToByteArray()

    private fun credential(response: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("type", "public-key")
        put("id", id)
        put("rawId", id)
        put("response", buildJsonObject(response))
        put("clientExtensionResults", JsonObject(emptyMap()))
    }
}

private fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
