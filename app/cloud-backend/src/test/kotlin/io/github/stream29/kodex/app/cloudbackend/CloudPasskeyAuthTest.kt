package io.github.stream29.kodex.app.cloudbackend

import com.webauthn4j.converter.util.ObjectConverter
import com.webauthn4j.data.attestation.authenticator.EC2COSEKey
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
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
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val passkeyAuthUnitTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("canonicalize the RP origin and only allow secure domains or localhost") {
        fun rp(scheme: String, host: String): PasskeyRelyingParty? {
            val url = "$scheme://$host"
            return PasskeyRelyingParty.from(EffectiveRequestOrigin(scheme, host, scheme == "https", url, url, false))
        }
        assertEquals(PasskeyRelyingParty("https://kodex.test", "kodex.test"), rp("https", "kodex.test:443"))
        assertEquals(PasskeyRelyingParty("http://localhost:9000", "localhost"), rp("http", "localhost:9000"))
        assertNull(rp("http", "kodex.test"))
        assertNull(rp("https", "127.0.0.1"))
    }

}

val cloudPasskeyAuthTest by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    test("replicas share bounded challenges, reject changed administrators and commit each verified challenge once") {
        val pool = adminPool()
        withIsolatedAuthDatabase(pool) { db ->
            withContext(Dispatchers.IO) {
                openBoundedReadOnlyCopy(db, pool.postgres.credentials).use { peer ->
                    val rp = PasskeyRelyingParty("https://kodex.test", "kodex.test")
                    val backendId = BackendInstanceId("passkey-test")
                    val admin = CloudAdminStore(db)
                    assertTrue(admin.initialize("admin", "initial"))
                    val tokens = PostgresDeviceTokenStore(db)
                    val store = CloudPasskeyStore(db)
                    val a = CloudPasskeyAuth(admin, store, tokens, backendId, challengeCapacity = 1)
                    val b = CloudPasskeyAuth(
                        CloudAdminStore(peer), CloudPasskeyStore(peer), PostgresDeviceTokenStore(peer), backendId, challengeCapacity = 1,
                    )
                    val owner = "operator"
                    fun options() = assertNotNull(a.registerOptions(rp, owner, "Laptop"))
                    fun expire() = db.transaction { exec("UPDATE cloud_passkey_challenges SET expires_at = now()") }
                    val stale = options()
                    val key = VirtualPasskey(rp, stale.user.id)
                    assertNull(b.loginOptions(rp))
                    assertTrue(admin.resetPassword("second"))
                    assertFailsWith<PasskeyRejected> { b.register(rp, owner, key.register(stale.challenge)) }
                    assertTrue(store.list().isEmpty())
                    expire()
                    val creation = options()
                    val registration = key.register(creation.challenge)
                    assertFailsWith<PasskeyRejected> { b.register(rp, "other", registration) }
                    val otherRp = rp.copy(origin = "https://kodex.test:9000")
                    val otherKey = VirtualPasskey(otherRp, creation.user.id)
                    assertFailsWith<PasskeyRejected> { b.register(otherRp, owner, otherKey.register(creation.challenge)) }
                    assertEquals("Laptop", assertNotNull(b.register(rp, owner, registration)).label)
                    assertFailsWith<PasskeyRejected> { a.register(rp, owner, registration) }

                    val registrationOnly = options()
                    assertFailsWith<PasskeyRejected> { b.login(rp, key.assert(registrationOnly.challenge, 0), 60) }
                    expire()
                    fun assertion() = key.assert(assertNotNull(a.loginOptions(rp)).challenge, 0)
                    val expired = assertion()
                    expire()
                    assertFailsWith<PasskeyRejected> { b.login(rp, expired, 60) }
                    val beforeReset = assertion()
                    assertTrue(admin.resetPassword("third"))
                    assertFailsWith<PasskeyRejected> { b.login(rp, beforeReset, 60) }
                    expire()
                    // Synced keys use zero counters: only challenge consumption can prevent a second session.
                    val request = assertion()
                    assertFailsWith<IllegalArgumentException> { b.login(rp, request, 0) }
                    assertNull(store.get(key.id)?.info?.lastUsedAt)
                    val session = assertNotNull(b.login(rp, request, 60))
                    assertEquals(BrowserAuthMethod.Passkey, tokens.verifyBrowserSession(session)?.method)
                    assertFailsWith<PasskeyRejected> { a.login(rp, request, 60) }
                    val race = assertion()
                    val sessions = listOf(a, b).map { auth ->
                        async {
                            try {
                                assertNotNull(auth.login(rp, race, 60))
                            } catch (_: PasskeyRejected) {
                                null
                            }
                        }
                    }.awaitAll()
                    assertEquals(1, sessions.filterNotNull().size)
                }
            }
        }
    }

    test("a 33rd distinct passkey registers and authenticates across replicas without dropping exclusions") {
        val pool = adminPool()
        withIsolatedAuthDatabase(pool) { db ->
            withContext(Dispatchers.IO) {
                openBoundedReadOnlyCopy(db, pool.postgres.credentials).use { peer ->
                    val rp = PasskeyRelyingParty("https://kodex.test", "kodex.test")
                    val backendId = BackendInstanceId("passkey-test")
                    val admin = CloudAdminStore(db)
                    assertTrue(admin.initialize("admin", "initial"))
                    val a = CloudPasskeyAuth(admin, CloudPasskeyStore(db), PostgresDeviceTokenStore(db), backendId)
                    val b = CloudPasskeyAuth(
                        CloudAdminStore(peer), CloudPasskeyStore(peer), PostgresDeviceTokenStore(peer), backendId,
                    )
                    val ids = mutableSetOf<String>()
                    val keys = List(33) { index ->
                        val options = assertNotNull(a.registerOptions(rp, "operator", "Key $index"))
                        assertEquals(ids, options.excludeCredentials.map { it.id }.toSet())
                        val key = VirtualPasskey(rp, options.user.id)
                        val saved = assertNotNull(b.register(rp, "operator", key.register(options.challenge)))
                        assertEquals(key.id, saved.id)
                        assertTrue(ids.add(saved.id))
                        key
                    }
                    assertEquals(ids, a.store.list().map { it.id }.toSet())
                    val challenge = assertNotNull(b.loginOptions(rp)).challenge
                    assertNotNull(a.login(rp, keys.last().assert(challenge, 1), 60))
                }
            }
        }
    }

    test("HTTP WebAuthn registers a public key, verifies real assertions, and rejects replay, cross-origin and counter rollback") {
        withIsolatedCloudStorage(adminPool(), prefix = "passkey_auth") { lease ->
            withContext(Dispatchers.IO) {
            val db = lease.database
            val rp = PasskeyRelyingParty("https://macbook-pro:8443", "macbook-pro")
            val admin = CloudAdminStore(db)
            assertTrue(admin.initialize("admin", AdminPasswordHash.hash("realistic admin password".toCharArray())))
            val tokens = PostgresDeviceTokenStore(db)
            val operator = tokens.createToken("test operator")
            val backendId = BackendInstanceId("passkey-test")
            val store = CloudPasskeyStore(db)
            val auth = CloudPasskeyAuth(admin, store, tokens, backendId)
            val registry = lease.agentCliRegistry("passkey")
            val agent = registry.issue(AgentCliHostKey(AgentId(1), "inv", EnvironmentId("node"), ConnectionGeneration(1)))
            val config = lease.namespaces.serverConfig(publicBaseUrl = rp.origin)
            val proxies = TrustedProxyAllowlist(emptyList())
            val scoped = CloudBusinessAuthentication(TestBusinessProtocolVersion, config, proxies, db, tokens, registry) {
                it == agent.hostKey
            }
            val subscriptions = CloudBusinessSubscriptions(CoroutineScope(currentCoroutineContext()), config)
            val admission = CloudCommandAdmission(lease.redis, config.commandAdmissionNamespace)
            val access = CloudAccessOperationsImpl(
                tokens, store, admin, CloudPasswordAuth(admin, null, lease.redis, config.commandAdmissionNamespace),
                "fixture", subscriptions::revokeDevice,
                CloudEnvironmentConnectStore(lease.redis, tokens, config.commandAdmissionNamespace),
            )
            try {
            testApplication {
                application {
                    installCloudJsonAndStatusPages()
                    routing {
                        installCloudPasskeyRoutes(
                            TestBusinessProtocolVersion,
                            config, proxies, db, tokens, registry, auth, backendId, lease.redis,
                        )
                        installCloudBusinessRoutes(scoped, subscriptions, admission, access = { access }) {
                            registerAccountAccessDomains()
                        }
                    }
                }

                suspend fun delete(id: String, token: String) =
                    client.request(BusinessHttpPrefix + GlobalBusinessRoutes.deletePasskey.relativePath) {
                        method = HttpMethod.Post
                        testBusinessProtocol()
                        header(HttpHeaders.Authorization, "Bearer $token")
                        header(BusinessCommandNonceHeader, "${System.currentTimeMillis()}.${UUID.randomUUID()}")
                        contentType(ContentType.Application.Json)
                        setBody(BusinessJson.encode(BusinessRequests.AccessId.serializer(), BusinessRequests.AccessId(id)))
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
                val list = client.request(BusinessHttpPrefix + GlobalBusinessRoutes.listPasskeys.relativePath) {
                    method = HttpMethod.Get
                    testBusinessProtocol()
                    header(HttpHeaders.Authorization, "Bearer ${agent.plaintextToken}")
                }
                assertEquals(HttpStatusCode.Forbidden, list.status)
                assertEquals(HttpStatusCode.Forbidden, delete("id", agent.plaintextToken).status)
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
                val deleted = delete(authenticator.id, operator.plaintextToken)
                assertEquals(HttpStatusCode.OK, deleted.status)
                assertEquals("true", deleted.bodyAsText())
                assertTrue(store.list().isEmpty())
            }
            } finally {
                subscriptions.stop()
            }
            }
        }
    }
}

private class VirtualPasskey(private val rp: PasskeyRelyingParty, private val userHandle: String) {
    private val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val rawId = sha256(key.public.encoded)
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
