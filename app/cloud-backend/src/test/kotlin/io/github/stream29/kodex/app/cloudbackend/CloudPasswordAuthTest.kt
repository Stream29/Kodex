package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemRequest
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val passwordAuthUnitTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("the Argon2id PHC format is salted and rejects wrong passwords") {
        val password = "unique correct password 🔑".toCharArray()
        val hash = AdminPasswordHash.hash(password)
        assertTrue(hash.startsWith("\$argon2id\$v=19\$m=19456,t=2,p=1\$"))
        assertNotEquals(hash, AdminPasswordHash.hash(password))
        assertTrue(AdminPasswordHash.verify(password, hash))
        assertFalse(AdminPasswordHash.verify("inaccurate password".toCharArray(), hash))
        assertFalse(AdminPasswordHash.verify(password, hash.replace("m=19456", "m=999999999")))
    }
}

val cloudPasswordAuthTest by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }

    test("replicas atomically share expiring IP quotas across clients, independently per operation") {
        withIsolatedCloudStorage(adminPool(), prefix = "ip_limits") { lease ->
            withContext(Dispatchers.IO) {
                val stoppedReplica = SharedRedisClient.open(RedisConnectionConfig(uri = lease.redisUri)).use { peer ->
                    val namespace = lease.commandAdmissionNamespace
                    val replicas = listOf(lease.redis, peer)
                    val passwords = replicas.map { CloudPasswordAuth(CloudAdminStore(lease.database), null, it, namespace) }
                    val ip = "192.0.2.1"
                    suspend fun setup(replica: Int, client: String = ip) =
                        passwords[replica].setup(client, "", "admin", charArrayOf())

                    val results = List(24) { async { setup(it % 2) } }.awaitAll()
                    assertEquals(10, results.count { it == CloudPasswordAuth.Outcome.AlreadyConfigured })
                    assertEquals(14, results.count { it == CloudPasswordAuth.Outcome.Limited })
                    assertEquals(CloudPasswordAuth.Outcome.AlreadyConfigured, setup(1, "192.0.2.2"))

                    val commands = peer.connectStrings().async()
                    val key = "$CommandAdmissionRedisRoot:$namespace:ip:password:${sha256Hex(ip)}"
                    assertTrue(commands.ttl(key).awaitRedisCancellable() in 1L..300L)
                    assertTrue(commands.expire(key, 30L).awaitRedisCancellable())
                    assertEquals(CloudPasswordAuth.Outcome.Limited, setup(0))
                    assertTrue(commands.ttl(key).awaitRedisCancellable() in 1L..30L)
                    assertTrue(commands.expire(key, 0L).awaitRedisCancellable())
                    assertEquals(CloudPasswordAuth.Outcome.AlreadyConfigured, setup(1))

                    val tokens = PostgresDeviceTokenStore(lease.database)
                    val stores = replicas.map { CloudEnvironmentConnectStore(it, tokens, namespace) }
                    val request = EnvironmentEnrollmentRedeemRequest(enrollmentToken = "invalid")
                    repeat(20) {
                        assertEquals(RedeemEnrollmentResult.InvalidOrExpired, stores[it % 2].redeem(ip, request))
                    }
                    for (store in stores) assertEquals(RedeemEnrollmentResult.RateLimited, store.redeem(ip, request))
                    passwords.last()
                }
                assertFailsWith<IllegalStateException> {
                    stoppedReplica.setup("192.0.2.3", "", "admin", charArrayOf())
                }
            }
        }
    }

    test("bootstrap, password cookies, scoped CLI issuance, reset, 429, and AgentCli 403 against PostgreSQL") {
        withIsolatedCloudStorage(adminPool(), prefix = "password_auth") { lease ->
            withContext(Dispatchers.IO) {
                val db = lease.database
                val store = CloudAdminStore(db)
                val tokens = PostgresDeviceTokenStore(db)
                val registry = lease.agentCliRegistry("password")
                val invocation = registry.issue(
                    AgentCliHostKey(AgentId(1), "test-invocation", EnvironmentId("node"), ConnectionGeneration(1)),
                )
                val adminPassword = "a sufficiently long password"
                val setupBody = """{"username":"admin","password":"$adminPassword","bootstrap_code":"code-from-log"}"""
                val browserBody = """{"username":"admin","password":"$adminPassword"}"""
                val cliBody = """{"username":"admin","password":"$adminPassword","role":"agent","label":"Workstation","environment_id":"node"}"""
                val (setupPath, passwordPath, cliPath) = listOf("/auth/setup", "/auth/login/password", "/auth/cli/login/password")
                val auth = CloudPasswordAuth(store, "code-from-log", lease.redis, lease.commandAdmissionNamespace)
                testApplication {
                    application {
                        installCloudJsonAndStatusPages()
                        routing {
                            installCloudPasswordRoutes(
                                TestBusinessProtocolVersion,
                                lease.namespaces.serverConfig(publicBaseUrl = "https://kodex.test"),
                                TrustedProxyAllowlist(emptyList()), db, tokens, registry, auth, BackendInstanceId("test"),
                            )
                        }
                    }

                    suspend fun send(path: String, body: String, bearer: String? = null, origin: String? = null) =
                        client.post(path) {
                            contentType(ContentType.Application.Json)
                            if (bearer != null) header(HttpHeaders.Authorization, "Bearer $bearer")
                            if (origin != null) header(HttpHeaders.Origin, origin)
                            setBody(body)
                        }

                    for ((path, body) in listOf(setupPath to setupBody, passwordPath to browserBody, cliPath to cliBody)) {
                        assertEquals(HttpStatusCode.Forbidden, send(path, body, invocation.plaintextToken).status)
                    }
                    assertNull(store.read())
                    assertEquals(HttpStatusCode.Forbidden, send(setupPath, setupBody, origin = "https://other.test").status)
                    assertEquals(HttpStatusCode.Unauthorized, send(setupPath, setupBody.replace("code-from-log", "wrong")).status)
                    assertEquals(HttpStatusCode.Created, send(setupPath, setupBody).status)
                    assertEquals(HttpStatusCode.Conflict, send(setupPath, setupBody).status)
                    assertEquals("admin", store.status().username)
                    assertFailsWith<PostgresFailure> { db.transaction { exec("UPDATE cloud_admin_user SET id = 2") } }

                    val browserResponse = send(passwordPath, browserBody)
                    assertEquals(HttpStatusCode.OK, browserResponse.status)
                    val cookie = assertNotNull(browserResponse.headers[HttpHeaders.SetCookie])
                    assertTrue(cookie.contains("Secure", ignoreCase = true))
                    assertTrue(cookie.contains("HttpOnly", ignoreCase = true))
                    assertTrue(cookie.contains("SameSite=Strict", ignoreCase = true))
                    val browserSessionId = cookie.substringBefore(';').substringAfter('=')
                    val browserSession = assertNotNull(tokens.verifyBrowserSession(browserSessionId))
                    assertEquals(BrowserAuthMethod.Password, browserSession.method)
                    assertNull(browserSession.token)
                    assertTrue(tokens.listTokens().isEmpty())

                    val cliResponse = send(cliPath, cliBody)
                    assertEquals(HttpStatusCode.Created, cliResponse.status)
                    val issued = WireJson.decodeFromString<IssuedDeviceToken>(cliResponse.bodyAsText())
                    assertEquals(TokenRole.EnvironmentAgent, issued.record.role)
                    assertEquals(EnvironmentId("node"), tokens.verifyDeviceToken(issued.plaintextToken)?.boundEnvironmentId)

                    val legacy = tokens.createToken("legacy")
                    val legacyCookie = tokens.createBrowserSession(legacy.record.tokenId, 60)
                    assertEquals(legacy.record.tokenId, tokens.verifyBrowserSession(legacyCookie)?.token?.tokenId)
                    assertTrue(store.resetPassword(AdminPasswordHash.hash("new recovery password".toCharArray())))
                    assertNull(tokens.verifyBrowserSession(browserSessionId))
                    assertNull(tokens.verifyBrowserSession(legacyCookie))
                    assertNotNull(tokens.verifyDeviceToken(legacy.plaintextToken))
                    repeat(5) { assertEquals(HttpStatusCode.Unauthorized, send(passwordPath, browserBody).status) }
                    assertEquals(HttpStatusCode.TooManyRequests, send(cliPath, cliBody).status)
                }
            }
        }
    }
}
