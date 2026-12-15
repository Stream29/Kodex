@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.ResponsesExecutionOptions
import io.github.stream29.kodex.agentstate.contract.ResponsesExplicitFields
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.builtInCatalog
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.application.install
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.plugins.origin
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.slf4j.MDC
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.EdECPrivateKey
import java.security.interfaces.RSAPrivateKey
import java.util.zip.GZIPInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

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

            // 3. EC (P-256) PKCS#8 + SEC1 (EC PRIVATE KEY) + Ed25519 + Encrypted PKCS#8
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

            val ecSec1Key = File(tempDir, "ec-sec1.key")
            runOpenSsl(
                "ec",
                "-in", ecKey.absolutePath,
                "-out", ecSec1Key.absolutePath,
            )
            assertTrue(ecSec1Key.readText().contains("BEGIN EC PRIVATE KEY"))
            val loadedEcSec1 = loadPemKeyStore(
                CloudTlsConfig(certificatePath = ecCert.absolutePath, privateKeyPath = ecSec1Key.absolutePath),
            )
            assertIs<ECPrivateKey>(loadedEcSec1.keyStore.getKey(loadedEcSec1.keyAlias, loadedEcSec1.privateKeyPassword))

            val edKey = File(tempDir, "ed25519.key")
            val edCert = File(tempDir, "ed25519.crt")
            runOpenSsl(
                "req", "-x509", "-newkey", "ed25519", "-nodes",
                "-keyout", edKey.absolutePath,
                "-out", edCert.absolutePath,
                "-days", "1",
                "-subj", "/CN=localhost",
            )
            val loadedEd = loadPemKeyStore(
                CloudTlsConfig(certificatePath = edCert.absolutePath, privateKeyPath = edKey.absolutePath),
            )
            assertIs<EdECPrivateKey>(loadedEd.keyStore.getKey(loadedEd.keyAlias, loadedEd.privateKeyPassword))

            val encryptedEcKey = File(tempDir, "ec-encrypted.key")
            runOpenSsl(
                "pkcs8", "-topk8", "-v2", "aes-256-cbc",
                "-in", ecKey.absolutePath,
                "-out", encryptedEcKey.absolutePath,
                "-passout", "pass:test-key-pass",
            )
            assertTrue(encryptedEcKey.readText().contains("BEGIN ENCRYPTED PRIVATE KEY"))
            val loadedEncryptedEc = loadPemKeyStore(
                CloudTlsConfig(
                    certificatePath = ecCert.absolutePath,
                    privateKeyPath = encryptedEcKey.absolutePath,
                    privateKeyPassword = "test-key-pass",
                ),
            )
            assertIs<ECPrivateKey>(
                loadedEncryptedEc.keyStore.getKey(loadedEncryptedEc.keyAlias, loadedEncryptedEc.privateKeyPassword),
            )
            assertFailsWith<IllegalArgumentException> {
                loadPemKeyStore(
                    CloudTlsConfig(certificatePath = ecCert.absolutePath, privateKeyPath = encryptedEcKey.absolutePath),
                )
            }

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
                CloudBackendServerConfig(host = "0.0.0.0", port = 8080),
            )
        }
        // Loopback without TLS, trustedProxies, or insecureHttp -> rejected
        assertFailsWith<IllegalArgumentException> {
            validateTransportConfig(
                CloudBackendServerConfig(host = "127.0.0.1", port = 8080),
            )
        }
        // Allowed with trustedProxies
        val proxyAllowlist = validateTransportConfig(
            CloudBackendServerConfig(
                host = "0.0.0.0",
                port = 8080,
                trustedProxies = listOf("10.0.0.0/8"),
            ),
        )
        assertTrue(proxyAllowlist.isTrusted("10.1.2.3"))

        // Allowed with explicit insecureHttp
        validateTransportConfig(
            CloudBackendServerConfig(
                host = "127.0.0.1",
                port = 8080,
                insecureHttp = true,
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
                    OAuthTarget.OpenAi(OpenAiOAuthTarget.CreateNew()),
                )
                assertEquals(emptyList(), openAiCandidates)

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

    test("AgentCliCredentialRegistry supports host-bound issue, rotate, expiry, and immediate revocation") {
        withTimeout(10.seconds) {
            var now = kotlin.time.Instant.parse("2026-12-03T00:00:00Z")
            val testClock = object : Clock {
                override fun now(): kotlin.time.Instant = now
            }
            val registry = AgentCliCredentialRegistry(clock = testClock)
            val revokedEvents = mutableListOf<Set<String>>()
            registry.setRevocationListener { revokedEvents.add(it) }

            val key1 = AgentCliHostKey(
                agentId = io.github.stream29.kodex.agentstorage.cleanmodels.AgentId(7),
                invocationId = "inv-1",
                environmentId = io.github.stream29.kodex.env.protocol.EnvironmentId("env-alpha"),
                connectionGeneration = io.github.stream29.kodex.env.protocol.ConnectionGeneration(1L),
            )
            val issued1 = registry.issue(key1, ttl = 10.seconds)
            assertTrue(issued1.plaintextToken.startsWith("kdx_cli_"))
            assertFalse(issued1.toString().contains(issued1.plaintextToken))
            assertEquals(key1, registry.verify(issued1.plaintextToken)?.hostKey)

            // Rotation revokes old credential for the same host key and issues a new one.
            val rotated = registry.rotate(key1, ttl = 10.seconds)
            assertNull(registry.verify(issued1.plaintextToken))
            assertEquals(key1, registry.verify(rotated.plaintextToken)?.hostKey)
            assertTrue(revokedEvents.any { issued1.credentialId in it })

            // Generation supersession revokes only that generation; terminal-scoped credentials survive.
            val keyGen2 = key1.copy(connectionGeneration = io.github.stream29.kodex.env.protocol.ConnectionGeneration(2L))
            val issuedGen2 = registry.issue(keyGen2, ttl = 10.seconds)
            val termRef = io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
            val keyTerm = key1.copy(connectionGeneration = null, terminalId = termRef)
            val issuedTerm = registry.issue(keyTerm, ttl = 10.seconds)
            registry.revokeByEnvironment(key1.environmentId, key1.connectionGeneration)
            assertNull(registry.verify(rotated.plaintextToken))
            assertNotNull(registry.verify(issuedGen2.plaintextToken))
            assertNotNull(registry.verify(issuedTerm.plaintextToken))
            assertEquals(setOf(issuedTerm.credentialId), registry.revokeByTerminal(termRef))
            assertNull(registry.verify(issuedTerm.plaintextToken))

            // Expiry invalidates credentials without DB churn.
            now = kotlin.time.Instant.parse("2026-12-03T00:00:11Z")
            assertNull(registry.verify(issuedGen2.plaintextToken))
        }
    }

    test("CloudOAuthCallbackHub matches reverse-proxy path-prefixed redirect URIs by internal callback target") {
        withTimeout(10.seconds) {
            val hub = CloudOAuthCallbackHub()
            val candidates = hub.candidateRedirectUris("https://proxy.example.com/kodex", OAuthTarget.Mcp("linear"))
            assertEquals(listOf("https://proxy.example.com/kodex/oauth/mcp/callback"), candidates)

            val listener = hub.openListener(this, OAuthTarget.Mcp("linear"), candidates)
            try {
                listener.armStateWithAdmission("prefixed-state") { true }
                val accepted = hub.handleCallback(
                    target = CloudOAuthCallbackTarget.Mcp,
                    query = mapOf("state" to listOf("prefixed-state"), "code" to listOf("auth-code-123")),
                    rawQuery = "state=prefixed-state&code=auth-code-123",
                )
                assertTrue(accepted)
                val callbackUrl = listener.awaitCallback()
                assertEquals(
                    "https://proxy.example.com/kodex/oauth/mcp/callback?state=prefixed-state&code=auth-code-123",
                    callbackUrl,
                )
            } finally {
                listener.closeAndJoin()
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

    test("Ktor XForwardedHeaders + ForwardedHeaders update call.request.origin only for trusted proxy peers") {
        withTimeout(15.seconds) {
            // 1. Trusted loopback peer (127.0.0.1/32): X-Forwarded-* and RFC 7239 Forwarded populate call.request.origin
            val trustedCfg = CloudBackendServerConfig(
                host = "127.0.0.1",
                port = 0,
                trustedProxies = listOf("127.0.0.1/32"),
            )
            val trustedAllowlist = validateTransportConfig(trustedCfg)
            val trustedEngine = embeddedServer(Jetty, configure = { configureCloudJetty(); connector { host = "127.0.0.1"; port = 0 } }) {
                installTrustedForwardedHeaders(trustedAllowlist)
                routing {
                    get("/origin") {
                        val eff = resolveEffectiveOrigin(call, trustedCfg, trustedAllowlist)
                        call.respond(
                            HttpStatusCode.OK,
                            "${call.request.origin.scheme}|${call.request.origin.serverHost}|${call.request.origin.serverPort}|${eff.origin}|${eff.viaTrustedProxy}",
                        )
                    }
                }
            }
            // 2. Untrusted peer (allowlist 10.99.0.0/16): spoofed X-Forwarded-* and Forwarded headers must NOT touch call.request.origin
            val untrustedCfg = CloudBackendServerConfig(
                host = "127.0.0.1",
                port = 0,
                trustedProxies = listOf("10.99.0.0/16"),
            )
            val untrustedAllowlist = validateTransportConfig(untrustedCfg)
            val untrustedEngine = embeddedServer(Jetty, configure = { configureCloudJetty(); connector { host = "127.0.0.1"; port = 0 } }) {
                installTrustedForwardedHeaders(untrustedAllowlist)
                routing {
                    get("/origin") {
                        val eff = resolveEffectiveOrigin(call, untrustedCfg, untrustedAllowlist)
                        call.respond(
                            HttpStatusCode.OK,
                            "${call.request.origin.scheme}|${call.request.origin.serverHost}|${eff.origin}|${eff.viaTrustedProxy}",
                        )
                    }
                }
            }
            val client = HttpClient(CIO)
            try {
                trustedEngine.startSuspend(wait = false)
                untrustedEngine.startSuspend(wait = false)
                val trustedPort = trustedEngine.engine.resolvedConnectors().single().port
                val untrustedPort = untrustedEngine.engine.resolvedConnectors().single().port

                val xfwd = client.get("http://127.0.0.1:$trustedPort/origin") {
                    header(HttpHeaders.XForwardedProto, "https")
                    header(HttpHeaders.XForwardedHost, "kodex.example.com")
                }.bodyAsText()
                assertEquals("https|kodex.example.com|443|https://kodex.example.com|true", xfwd)

                // Forwarded (RFC 7239) plugin is removed (§1.6.1); only single-hop X-Forwarded-* is trusted.
                val rfc7239 = client.get("http://127.0.0.1:$trustedPort/origin") {
                    header(HttpHeaders.Forwarded, """proto=https;host="kodex.example.com:8443"""")
                }.bodyAsText()
                assertEquals("http|127.0.0.1|$trustedPort|http://127.0.0.1:$trustedPort|true", rfc7239)

                val spoofed = client.get("http://127.0.0.1:$untrustedPort/origin") {
                    header(HttpHeaders.XForwardedProto, "https")
                    header(HttpHeaders.XForwardedHost, "evil.example")
                    header(HttpHeaders.Forwarded, "proto=https;host=evil.example")
                }.bodyAsText()
                assertEquals(
                    "http|127.0.0.1|http://127.0.0.1:$untrustedPort|false",
                    spoofed,
                )
            } finally {
                client.close()
                trustedEngine.stopSuspend(100, 1_000)
                untrustedEngine.stopSuspend(100, 1_000)
            }
        }
    }

    test("ContentNegotiation, RequestBodyLimit, NoStoreHeadersPlugin, and RpcProtocolVersionPlugin enforce wire contracts") {
        var cliHandled = 0
        testApplication {
            application {
                installCloudJsonAndStatusPages()
                routing {
                    route("/api/v1") {
                        install(NoStoreHeadersPlugin)
                        install(RequestBodyLimit) {
                            bodyLimit { MaxJsonBodyBytes.toLong() }
                        }
                        post("/login") {
                            val req = call.receive<LoginRequest?>()
                            val tok = req?.token?.trim()
                            if (tok.isNullOrEmpty()) {
                                call.respond(HttpStatusCode.BadRequest, CloudErrorResponse("Device token is required."))
                                return@post
                            }
                            call.respond(HttpStatusCode.OK, CloudErrorResponse("ok:$tok"))
                        }
                    }
                    route("/rpc/v1") {
                        install(NoStoreHeadersPlugin)
                        install(RpcProtocolVersionPlugin) { protocolVersion = TestBusinessProtocolVersion }
                        get {
                            call.respond(HttpStatusCode.OK, CloudErrorResponse("ok"))
                        }
                    }
                    route("/api/cli") {
                        install(RpcProtocolVersionPlugin) {
                            protocolVersion = TestBusinessProtocolVersion
                            requireHeader = true
                        }
                        post {
                            cliHandled++
                            call.respond(HttpStatusCode.NoContent)
                        }
                    }
                }
            }

            val malformed = client.post("/api/v1/login") {
                contentType(ContentType.Application.Json)
                setBody("{not-valid-json")
            }
            assertEquals(HttpStatusCode.BadRequest, malformed.status)
            assertEquals("no-store", malformed.headers[HttpHeaders.CacheControl])

            val oversized = client.post("/api/v1/login") {
                contentType(ContentType.Application.Json)
                setBody("""{"token":"${"x".repeat(MaxJsonBodyBytes + 256)}"}""")
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, oversized.status)
            assertEquals("no-store", oversized.headers[HttpHeaders.CacheControl])

            val badProtoQuery = client.get("/rpc/v1?protocol=0.0.1")
            assertEquals(HttpStatusCode.UpgradeRequired, badProtoQuery.status)
            assertEquals("no-store", badProtoQuery.headers[HttpHeaders.CacheControl])

            val badProtoHeader = client.get("/rpc/v1") {
                header(BusinessProtocolHeader, "0.0.1")
            }
            assertEquals(HttpStatusCode.UpgradeRequired, badProtoHeader.status)

            val okProto = client.get("/rpc/v1?protocol=$TestBusinessProtocolVersion")
            assertEquals(HttpStatusCode.OK, okProto.status)

            val cliUrl = "/api/cli?protocol=$TestBusinessProtocolVersion"
            val queryOnly = client.post(cliUrl)
            assertEquals(HttpStatusCode.UpgradeRequired, queryOnly.status)
            assertEquals("no-store", queryOnly.headers[HttpHeaders.CacheControl])
            assertEquals(HttpStatusCode.UpgradeRequired, client.post(cliUrl) {
                header(BusinessProtocolHeader, "0.0.1")
            }.status)
            assertEquals(HttpStatusCode.UpgradeRequired, client.post(cliUrl) {
                header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                header(BusinessProtocolHeader, TestBusinessProtocolVersion)
            }.status)
            assertEquals(0, cliHandled)
            assertEquals(HttpStatusCode.NoContent, client.post("/api/cli") {
                header(BusinessProtocolHeader, TestBusinessProtocolVersion)
            }.status)
            assertEquals(1, cliHandled)
        }
    }

    test("CallId populates X-Request-Id and MDC requestId while Compression scopes gzip strictly to /api/* JSON") {
        testApplication {
            application {
                installCloudJsonAndStatusPages()
                installCloudCallObservabilityAndCompression()
                routing {
                    get("/api/v1/echo") {
                        val mdcId = MDC.get("requestId")
                        call.respond(HttpStatusCode.OK, CloudErrorResponse("mdc=$mdcId:${"payload-".repeat(64)}"))
                    }
                    get("/healthz") {
                        call.respond(HttpStatusCode.OK, CloudErrorResponse("health:${"payload-".repeat(64)}"))
                    }
                }
            }

            // 1. Auto-generated UUID X-Request-Id + MDC propagation + gzip compression on /api/v1/*
            val apiResp = client.get("/api/v1/echo") {
                header(HttpHeaders.AcceptEncoding, "gzip")
            }
            assertEquals(HttpStatusCode.OK, apiResp.status)
            val generatedReqId = apiResp.headers[HttpHeaders.XRequestId]
            assertNotNull(generatedReqId)
            assertTrue(generatedReqId.length >= 32)
            assertEquals("gzip", apiResp.headers[HttpHeaders.ContentEncoding])
            val decompressed = GZIPInputStream(ByteArrayInputStream(apiResp.bodyAsBytes())).bufferedReader().readText()
            assertTrue(decompressed.contains("mdc=$generatedReqId:"), "Expected MDC requestId in payload: $decompressed")

            // 2. Caller-supplied valid X-Request-Id is echoed and bound to MDC
            val customResp = client.get("/api/v1/echo") {
                header(HttpHeaders.XRequestId, "req_Custom-Trace.42")
            }
            assertEquals("req_Custom-Trace.42", customResp.headers[HttpHeaders.XRequestId])
            assertTrue(customResp.bodyAsText().contains("mdc=req_Custom-Trace.42:"))

            // 3. Non-/api/ routes are never compressed by dynamic Compression plugin
            val healthResp = client.get("/healthz") {
                header(HttpHeaders.AcceptEncoding, "gzip")
            }
            assertEquals(HttpStatusCode.OK, healthResp.status)
            assertNull(healthResp.headers[HttpHeaders.ContentEncoding])
        }
    }

    test("runReadinessChecks executes all three probes concurrently and enforces strict timeout on stalled probe") {
        withTimeout(5.seconds) {
            val allStarted = CompletableDeferred<Unit>()
            var startedCount = 0
            val lock = Any()
            suspend fun markStartedAndWait() {
                val completeNow = synchronized(lock) {
                    startedCount++
                    startedCount == 3
                }
                if (completeNow) {
                    allStarted.complete(Unit)
                } else {
                    allStarted.await()
                }
            }

            // All 3 must start concurrently to release the barrier!
            val healthy = runReadinessChecks(
                timeout = 2.seconds,
                checkPostgres = { markStartedAndWait(); true },
                checkRedis = { markStartedAndWait(); true },
                checkTurnWakeupWorker = { markStartedAndWait(); true },
            )
            assertEquals(Triple(true, true, true), healthy)

            // Stalled Redis check times out strictly without failing healthy PG/wakeup worker checks!
            val startedAt = TimeSource.Monotonic.markNow()
            val degraded = runReadinessChecks(
                timeout = 250.milliseconds,
                checkPostgres = { true },
                checkRedis = { delay(10.seconds); true },
                checkTurnWakeupWorker = { true },
            )
            val elapsed = startedAt.elapsedNow()
            assertEquals(Triple(true, false, true), degraded)
            assertTrue(elapsed < 1.5.seconds, "Expected strict 250ms timeout, took $elapsed")
        }
    }

    test("execution validation retains explicit values and clears private options only on a changed binding") {
        fun catalog(id: String, protocol: ProviderProtocol): ProviderCatalogEntry {
            val models = protocol.responsesProtocol.builtInCatalog
            return ProviderCatalogEntry(
                ProviderSummary(
                    id, id, protocol, setOf(ProviderCapability.Llm), ProviderCompactionStrategy.LocalSummary(),
                    updatedAt = kotlin.time.Instant.fromEpochMilliseconds(0),
                ),
                models,
                ModelCatalogStatus(source = ModelCatalogSource.Remote, modelCount = models.size),
            )
        }
        val catalogs = listOf(
            catalog("p-openai", ProviderProtocol.CodexApi),
            catalog("ds", ProviderProtocol.DeepSeekResponses),
        ).associateBy { it.provider.id }
        val validator = CloudExecutionTargetValidator(
            bridge = CloudEnvironmentRuntimeBridge(),
            findAcpClient = { null },
            resolveResponses = { old, patch ->
                val id = patch.providerId ?: old?.providerId ?: "ds"
                catalogs[id]?.chooseResponses(old?.toSelection(), patch.model, patch.reasoningEffort, patch.serviceTier)?.bind(id)
            },
        )
        val cwd = AgentCwd("local", "/workspace")
        val base = AgentProviderConfig.Responses("p-openai", OpenAiModelId("gpt-6.3-astra"), ReasoningEffort.Medium)
        val previous = KodexAgentSettings(cwd = cwd, runner = AgentRunnerSettings.fresh(base))
        val old = previous.runner as AgentRunnerSettings.Responses
        val options = ResponsesExecutionOptions(
            old.reasoningSummary, old.reasoningContext, old.toolChoice, true, old.include, old.text, "private",
        )
        val providerOnly = ResponsesExplicitFields(providerId = true, model = false, reasoningEffort = false, serviceTier = false)
        val switched = assertIs<ExecutionReconfigureHooks.Validation.Accepted>(
            validator.validate(previous, cwd, base.copy(providerId = "ds"), providerOnly, options),
        )
        val deepSeek = AgentProviderConfig.Responses("ds", OpenAiModelId("deepseek-flash"), ReasoningEffort.High)
        assertEquals(deepSeek, switched.normalizedConfig)
        assertEquals(options.copy(parallelToolCalls = false, promptCacheKey = null), switched.normalizedResponsesOptions)
        assertIs<ExecutionReconfigureHooks.Validation.Rejected>(
            validator.validate(previous, cwd, deepSeek.copy(reasoningEffort = ReasoningEffort.Medium)),
        )

        val rejected = assertIs<ExecutionReconfigureHooks.Validation.Rejected>(
            validator.validate(previous, cwd, base.copy(reasoningEffort = ReasoningEffort.Custom("future-mode"))),
        )
        assertEquals(SwitchLlmRejection.Unsupported, rejected.reason)
        assertTrue("future-mode" in rejected.detail)

        for (effort in listOf(ReasoningEffort.Max, ReasoningEffort.Auto)) {
            val accepted = assertIs<ExecutionReconfigureHooks.Validation.Accepted>(
                validator.validate(previous, cwd, base.copy(reasoningEffort = effort), responsesOptions = options),
            )
            assertEquals(base.copy(reasoningEffort = effort), accepted.normalizedConfig)
            assertEquals(options, accepted.normalizedResponsesOptions)
        }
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
