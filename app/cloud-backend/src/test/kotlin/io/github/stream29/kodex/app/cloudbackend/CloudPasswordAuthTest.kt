package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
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
import java.util.UUID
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

    test("per-IP sliding window releases requests one at a time as timestamps age out") {
        var time = 0L
        val limiter = PasswordAttemptLimiter(maxAttempts = 2, windowNanos = 100, nanoTime = { time })
        assertTrue(limiter.tryAcquire("one"))
        time = 10
        assertTrue(limiter.tryAcquire("one"))
        assertFalse(limiter.tryAcquire("one"))
        assertTrue(limiter.tryAcquire("two"))
        time = 100
        assertTrue(limiter.tryAcquire("one"))
        assertFalse(limiter.tryAcquire("one"))
        time = 110
        assertTrue(limiter.tryAcquire("one"))
    }

}

val cloudPasswordAuthTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("bootstrap, password cookies, scoped CLI issuance, reset, 429, and AgentCli 403 against PostgreSQL") {
        withCloudAuthTestDatabase { db ->
            val store = CloudAdminStore(db)
            val tokens = PostgresDeviceTokenStore(db)
            val registry = AgentCliCredentialRegistry()
            val invocation = registry.issue(
                AgentCliHostKey(AgentId(1), "test-invocation", EnvironmentId("node"), ConnectionGeneration(1)),
            )
            val adminPassword = "a sufficiently long password"
            val setupBody = """{"username":"admin","password":"$adminPassword","bootstrap_code":"code-from-log"}"""
            val browserBody = """{"username":"admin","password":"$adminPassword"}"""
            val cliBody = """{"username":"admin","password":"$adminPassword","role":"agent","label":"Workstation","environment_id":"node"}"""
            val (setupPath, passwordPath, cliPath) = listOf("/auth/setup", "/auth/login/password", "/auth/cli/login/password")
            val auth = CloudPasswordAuth(store, "code-from-log")
            testApplication {
                application {
                    installCloudJsonAndStatusPages()
                    routing {
                        installCloudPasswordRoutes(
                            TestBusinessProtocolVersion,
                            CloudBackendServerConfig(publicBaseUrl = "https://kodex.test", insecureHttp = true),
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

internal fun withCloudAuthTestDatabase(block: (PostgresDatabase) -> Unit) {
    openCloudAuthTestDatabase().use { block(it.database) }
}

internal fun openCloudAuthTestDatabase(): CloudAuthTestDatabase {
    val postgres = requireCloudTestPostgres()
    val schema = "auth_test_${UUID.randomUUID().toString().replace("-", "")}"
    val admin = PostgresDatabase.open(postgres.config, postgres.credentials)
    try {
        admin.transaction { exec("CREATE SCHEMA \"$schema\"") }
        val fixture = CloudAuthTestDatabase(admin, schema, PostgresDatabase.open(
            postgres.config.copy(schema = schema), postgres.credentials,
        ))
        try {
            ensureCloudAuthSchema(fixture.database)
            return fixture
        } catch (failure: Throwable) {
            kotlin.runCatching { fixture.database.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    } catch (failure: Throwable) {
        kotlin.runCatching { dropCloudAuthTestSchema(admin, schema) }.exceptionOrNull()?.let(failure::addSuppressed)
        kotlin.runCatching { admin.close() }.exceptionOrNull()?.let(failure::addSuppressed)
        throw failure
    }
}

internal class CloudAuthTestDatabase(
    private val admin: PostgresDatabase,
    private val schema: String,
    val database: PostgresDatabase,
) : AutoCloseable {
    override fun close() = admin.use {
        try {
            database.close()
        } finally {
            dropCloudAuthTestSchema(admin, schema)
        }
    }
}

private fun dropCloudAuthTestSchema(admin: PostgresDatabase, schema: String) {
    admin.transaction { exec("DROP SCHEMA IF EXISTS \"$schema\" CASCADE") }
}
