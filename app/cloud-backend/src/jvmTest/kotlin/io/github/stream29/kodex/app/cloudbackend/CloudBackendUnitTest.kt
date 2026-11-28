@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.RSAPrivateKey
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

val cloudBackendUnitTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("PEM TLS loader loads RSA PKCS#8, EC PKCS#8, and RSA PKCS#1 private keys into PKCS12 KeyStore") {
        val tempDir = Files.createTempDirectory("kodex-cloud-tls-unit-").toFile()
        try {
            // 1. RSA PKCS#8 + self-signed cert
            val rsaKey = File(tempDir, "rsa-pkcs8.key")
            val rsaCert = File(tempDir, "rsa.crt")
            runOpenSsl(
                "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                "-keyout", rsaKey.absolutePath,
                "-out", rsaCert.absolutePath,
                "-days", "1",
                "-subj", "/CN=localhost",
            )
            val loadedRsa = loadPemKeyStore(
                CloudTlsConfig(certificatePath = rsaCert.absolutePath, privateKeyPath = rsaKey.absolutePath),
            )
            val rsaPrivate = loadedRsa.keyStore.getKey(loadedRsa.keyAlias, loadedRsa.privateKeyPassword)
            assertIs<RSAPrivateKey>(rsaPrivate)
            assertEquals(1, loadedRsa.keyStore.getCertificateChain(loadedRsa.keyAlias).size)

            // 2. RSA PKCS#1 (BEGIN RSA PRIVATE KEY)
            val rsaPkcs1 = File(tempDir, "rsa-pkcs1.key")
            runOpenSsl(
                "rsa", "-traditional",
                "-in", rsaKey.absolutePath,
                "-out", rsaPkcs1.absolutePath,
            )
            assertTrue(rsaPkcs1.readText().contains("BEGIN RSA PRIVATE KEY"))
            val loadedPkcs1 = loadPemKeyStore(
                CloudTlsConfig(certificatePath = rsaCert.absolutePath, privateKeyPath = rsaPkcs1.absolutePath),
            )
            assertIs<RSAPrivateKey>(loadedPkcs1.keyStore.getKey(loadedPkcs1.keyAlias, loadedPkcs1.privateKeyPassword))

            // 3. EC (P-256) PKCS#8 + self-signed cert
            val ecKey = File(tempDir, "ec-pkcs8.key")
            val ecCert = File(tempDir, "ec.crt")
            runOpenSsl(
                "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
                "-keyout", ecKey.absolutePath,
                "-out", ecCert.absolutePath,
                "-days", "1",
                "-subj", "/CN=localhost",
            )
            val loadedEc = loadPemKeyStore(
                CloudTlsConfig(certificatePath = ecCert.absolutePath, privateKeyPath = ecKey.absolutePath),
            )
            val ecPrivate = loadedEc.keyStore.getKey(loadedEc.keyAlias, loadedEc.privateKeyPassword)
            assertIs<ECPrivateKey>(ecPrivate)
            assertEquals(1, loadedEc.keyStore.getCertificateChain(loadedEc.keyAlias).size)

            // 4. Redaction & error handling
            val redactedConfig = CloudTlsConfig(rsaCert.absolutePath, rsaKey.absolutePath, "super-secret-pass")
            assertFalse(redactedConfig.toString().contains("super-secret-pass"))
            assertTrue(redactedConfig.toString().contains("<redacted>"))

            assertFailsWith<IllegalArgumentException> {
                loadPemKeyStoreFromStrings("not a cert", "not a key")
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    test("TrustedProxyAllowlist matches IPv4/IPv6 CIDRs, IPv4-mapped IPv6, and rejects invalid entries") {
        val allowlist = TrustedProxyAllowlist(listOf("127.0.0.1/32", "10.20.0.0/16", "::1/128", "fc00::/7"))
        assertTrue(allowlist.isTrusted("127.0.0.1"))
        assertTrue(allowlist.isTrusted("::ffff:127.0.0.1"))
        assertTrue(allowlist.isTrusted("10.20.30.40"))
        assertFalse(allowlist.isTrusted("10.21.0.1"))
        assertTrue(allowlist.isTrusted("::1"))
        assertTrue(allowlist.isTrusted("[::1]"))
        assertTrue(allowlist.isTrusted("fd12:3456:789a::1"))
        assertFalse(allowlist.isTrusted("2001:db8::1"))
        assertFalse(allowlist.isTrusted("evil.example"))
        assertFalse(allowlist.isTrusted(null))

        assertFailsWith<IllegalArgumentException> {
            TrustedProxyAllowlist(listOf("not-an-ip/24"))
        }
        assertFailsWith<IllegalArgumentException> {
            TrustedProxyAllowlist(listOf("10.0.0.0/33"))
        }
    }

    test("validateTransportConfig refuses non-loopback plain HTTP unless trustedProxies or insecureHttp is supplied") {
        // Non-loopback without TLS, trustedProxies, or insecureHttp -> rejected
        assertFailsWith<IllegalArgumentException> {
            validateTransportConfig(
                CloudBackendServerConfig(host = "0.0.0.0", port = 8080, workingDirectory = "/tmp"),
            )
        }
        // Loopback without TLS, trustedProxies, or insecureHttp -> rejected
        assertFailsWith<IllegalArgumentException> {
            validateTransportConfig(
                CloudBackendServerConfig(host = "127.0.0.1", port = 8080, workingDirectory = "/tmp"),
            )
        }
        // Allowed with trustedProxies
        val proxyAllowlist = validateTransportConfig(
            CloudBackendServerConfig(
                host = "0.0.0.0",
                port = 8080,
                trustedProxies = listOf("10.0.0.0/8"),
                workingDirectory = "/tmp",
            ),
        )
        assertTrue(proxyAllowlist.isTrusted("10.1.2.3"))

        // Allowed with explicit insecureHttp
        validateTransportConfig(
            CloudBackendServerConfig(
                host = "127.0.0.1",
                port = 8080,
                insecureHttp = true,
                workingDirectory = "/tmp",
            ),
        )
    }

    test("originsMatch normalizes default ports and rejects mismatched or malformed origins") {
        assertTrue(originsMatch("https://kodex.example.com", "https://kodex.example.com:443"))
        assertTrue(originsMatch("HTTPS://KODEX.EXAMPLE.COM:443", "https://kodex.example.com"))
        assertTrue(originsMatch("http://127.0.0.1:80", "http://127.0.0.1"))
        assertTrue(originsMatch("https://127.0.0.1:8443", "https://127.0.0.1:8443"))
        assertFalse(originsMatch("http://kodex.example.com", "https://kodex.example.com"))
        assertFalse(originsMatch("https://evil.example", "https://kodex.example.com"))
        assertFalse(originsMatch("https://kodex.example.com:8443", "https://kodex.example.com:8444"))
        assertFalse(originsMatch("https://kodex.example.com/path", "https://kodex.example.com"))
        assertFalse(originsMatch("null", "https://kodex.example.com"))
    }

    test("CloudOAuthCallbackHub enforces atomic admission, structural validation, and single-use win") {
        withTimeout(10.seconds) {
            coroutineScope {
                val hub = CloudOAuthCallbackHub()
                val mcpCandidates = hub.candidateRedirectUris("https://kodex.example.com/", OAuthTarget.Mcp("linear"))
                assertEquals(listOf("https://kodex.example.com/oauth/mcp/callback"), mcpCandidates)
                val openAiCandidates = hub.candidateRedirectUris(
                    "https://kodex.example.com",
                    OAuthTarget.OpenAi(io.github.stream29.kodex.cli.settings.KodexAuthSource.Kodex),
                )
                assertEquals(listOf("https://kodex.example.com/oauth/openai/callback"), openAiCandidates)

                val listener = hub.openListener(this, OAuthTarget.Mcp("linear"), mcpCandidates)
                try {
                    // Before arming -> rejected
                    assertFalse(
                        hub.handleCallback(
                            "/oauth/mcp/callback",
                            mapOf("state" to listOf("st-1"), "code" to listOf("abc")),
                            "state=st-1&code=abc",
                        ),
                    )

                    var admitCalls = 0
                    listener.armStateWithAdmission("st-1") {
                        admitCalls++
                        admitCalls >= 2 // First admission rejects without consuming; second admits!
                    }

                    // Structural rejections (do not invoke admit)
                    assertFalse(
                        hub.handleCallback(
                            "/oauth/mcp/callback",
                            mapOf("state" to listOf("st-1"), "code" to listOf("   ")),
                            "state=st-1&code=+++",
                        ),
                    )
                    assertFalse(
                        hub.handleCallback(
                            "/oauth/mcp/callback",
                            mapOf("state" to listOf("st-1"), "code" to listOf("a", "b")),
                            "state=st-1&code=a&code=b",
                        ),
                    )
                    assertFalse(
                        hub.handleCallback(
                            "/oauth/mcp/callback",
                            mapOf("state" to listOf("st-1"), "code" to listOf("a"), "error" to listOf("denied")),
                            "state=st-1&code=a&error=denied",
                        ),
                    )
                    assertEquals(0, admitCalls)

                    // First structurally valid callback -> admit returns false -> rejected without consuming!
                    assertFalse(
                        hub.handleCallback(
                            "/oauth/mcp/callback",
                            mapOf("state" to listOf("st-1"), "code" to listOf("first-try")),
                            "state=st-1&code=first-try",
                        ),
                    )
                    assertEquals(1, admitCalls)

                    // Second structurally valid callback -> admit returns true -> wins atomically!
                    val waiter = async { listener.awaitCallback() }
                    assertTrue(
                        hub.handleCallback(
                            "/oauth/mcp/callback",
                            mapOf("state" to listOf("st-1"), "code" to listOf("winning-code")),
                            "state=st-1&code=winning-code",
                        ),
                    )
                    assertEquals(
                        "https://kodex.example.com/oauth/mcp/callback?state=st-1&code=winning-code",
                        waiter.await(),
                    )
                    assertEquals(2, admitCalls)

                    // Third callback with same state -> rejected (single-use)
                    assertFalse(
                        hub.handleCallback(
                            "/oauth/mcp/callback",
                            mapOf("state" to listOf("st-1"), "code" to listOf("replay-code")),
                            "state=st-1&code=replay-code",
                        ),
                    )
                } finally {
                    listener.closeAndJoin()
                }
            }
        }
    }

    test("KtorOpenAiDeviceAuthGateway starts and polls OpenAI Device Code Auth via mock HttpClient") {
        withTimeout(10.seconds) {
            var pollCount = 0
            val engine = MockEngine { request ->
                when (request.url.toString()) {
                    "https://mock.openai.test/device/start" -> respond(
                        content = """{"device_auth_id":"dev-123","user_code":"ABCD-EFGH","interval":7}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                    "https://mock.openai.test/device/poll" -> {
                        pollCount++
                        when (pollCount) {
                            1 -> respond(
                                content = """{"error":"authorization_pending"}""",
                                status = HttpStatusCode.Forbidden,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                            2 -> respond(
                                content = """{"authorization_code":"secret-auth-code-never-logged"}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                            else -> respond(
                                content = """{"error":"expired_token"}""",
                                status = HttpStatusCode.BadRequest,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    }
                    else -> error("Unexpected URL: ${request.url}")
                }
            }
            val client = HttpClient(engine)
            try {
                val gateway = KtorOpenAiDeviceAuthGateway(
                    config = CloudOAuthOpenAiConfig(
                        deviceAuthStartUrl = "https://mock.openai.test/device/start",
                        deviceAuthPollUrl = "https://mock.openai.test/device/poll",
                        verificationUri = "https://auth.openai.com/codex/device",
                    ),
                    httpClient = client,
                )
                val started = gateway.startDeviceAuth()
                assertEquals("dev-123", started.deviceAuthId)
                assertEquals("ABCD-EFGH", started.userCode)
                assertEquals("https://auth.openai.com/codex/device", started.verificationUri)
                assertEquals(7, started.intervalSeconds)

                val firstPoll = gateway.pollDeviceAuth("dev-123", "ABCD-EFGH")
                assertEquals("pending", firstPoll.status)
                assertNull(firstPoll.error)

                val secondPoll = gateway.pollDeviceAuth("dev-123", "ABCD-EFGH")
                assertEquals("completed", secondPoll.status)
                assertNull(secondPoll.error)

                val thirdPoll = gateway.pollDeviceAuth("dev-123", "ABCD-EFGH")
                assertEquals("failed", thirdPoll.status)
                assertNotNull(thirdPoll.error)
            } finally {
                client.close()
            }
        }
    }

    test("CLI command tree, SSL mode parsing, and IssuedDeviceToken redaction work cleanly") {
        assertEquals(PostgresSslMode.Disable, parsePostgresSslMode("disable"))
        assertEquals(PostgresSslMode.Require, parsePostgresSslMode("REQUIRE"))
        assertEquals(PostgresSslMode.VerifyCa, parsePostgresSslMode("verify-ca"))
        assertEquals(PostgresSslMode.VerifyFull, parsePostgresSslMode("verify-full"))
        assertFailsWith<IllegalArgumentException> { parsePostgresSslMode("prefer") }

        val issued = IssuedDeviceToken(
            record = DeviceTokenRecord(
                tokenId = "tok_123",
                label = "workstation",
                createdAt = Clock.System.now(),
            ),
            plaintextToken = "kdx_very_secret_plaintext_token",
        )
        assertFalse(issued.toString().contains("kdx_very_secret_plaintext_token"))
        assertTrue(issued.toString().contains("<redacted>"))

        val cli = buildCloudBackendCli()
        assertEquals("kodex-cloud-backend", cli.commandName)
    }
}

internal fun runOpenSsl(vararg args: String) {
    val process = ProcessBuilder(listOf("openssl") + args)
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.bufferedReader().readText()
    val exit = process.waitFor()
    check(exit == 0) { "openssl ${args.joinToString(" ")} failed with exit $exit:\n$output" }
}
