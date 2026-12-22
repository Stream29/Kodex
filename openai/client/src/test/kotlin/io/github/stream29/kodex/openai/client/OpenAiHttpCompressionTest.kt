package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import com.github.luben.zstd.ZstdInputStream
import io.github.stream29.kodex.openai.ProviderTarget
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val SyntheticCompressionToken = "sk-proj-synthetic-compression-token-123456"

val openAiHttpCompressionTest by testSuite {
    test("OkHttp header selection keeps the first nonblank value in wire order") {
        val response = Response.Builder()
            .request(Request.Builder().url("https://example.test/").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .addHeader("X-Id", " ")
            .addHeader("x-id", "first")
            .addHeader("X-ID", "second")
            .addHeader("x-id", "")
            .addHeader("X-Empty", "\t")
            .build()
        assertEquals("first", response.firstNonBlankHeader("X-Id"))
        assertNull(response.firstNonBlankHeader("x-empty"))
        assertNull(response.firstNonBlankHeader("missing"))
    }

    test("frame headers select the first valid HTTP string across matching keys and one array level") {
        val ignored = listOf(
            JsonNull, JsonPrimitive(12), JsonPrimitive(false), JsonObject(mapOf("x" to JsonPrimitive("nested"))),
            JsonPrimitive(" \t"), JsonPrimitive("bad\rvalue"),
            JsonPrimitive("bad\nvalue"), JsonPrimitive("bad\u0000"), JsonPrimitive("bad\u001f"),
            JsonPrimitive("bad\u007f"), JsonPrimitive("café"),
        )
        for (value in ignored) {
            assertNull(JsonObject(mapOf("X" to value)).firstNonBlankHeader("x"), value.toString())
        }
        val token = " \topaque ~ "
        assertEquals(token, JsonObject(mapOf("X" to JsonPrimitive(token))).firstNonBlankHeader("x"))
        val nested = JsonArray(listOf(JsonPrimitive("nested")))
        val invalidArray = JsonArray(ignored + listOf(nested))
        assertNull(JsonObject(mapOf("x" to invalidArray)).firstNonBlankHeader("x"))
        val headers = JsonObject(linkedMapOf(
            "other" to JsonPrimitive("wrong"),
            "X-Id" to invalidArray,
            "x-ID" to JsonArray(invalidArray + JsonPrimitive(token) + JsonPrimitive("later")),
            "x-id" to JsonPrimitive("last"),
        ))
        assertEquals(token, headers.firstNonBlankHeader("X-ID"))
    }

    test("endpoint normalization canonicalizes host case, default port, and trailing slash while rejecting invalid forms") {
        assertTrue(OpenAiClientConfig().requestCompressionOverrides.isEmpty())

        val canonical = OpenAiCompressionEndpoint.parse("https://chatgpt.com/backend-api/codex")
        assertEquals("https", canonical.scheme)
        assertEquals("chatgpt.com", canonical.host)
        assertEquals(443, canonical.effectivePort)
        assertEquals("/backend-api/codex", canonical.basePath)

        assertEquals(canonical, OpenAiCompressionEndpoint.parse("HTTPS://CHATGPT.COM:443/backend-api/codex/"))
        assertEquals(
            OpenAiCompressionEndpoint.parse("https://example.test"),
            OpenAiCompressionEndpoint.parse("https://EXAMPLE.TEST:443/"),
        )
        assertNotEquals(canonical, OpenAiCompressionEndpoint.parse("https://chatgpt.com:8443/backend-api/codex"))
        assertNotEquals(canonical, OpenAiCompressionEndpoint.parse("https://chatgpt.com/Backend-Api/codex"))
        assertNotEquals(canonical, OpenAiCompressionEndpoint.parse("https://chatgpt.com/v1"))

        val loopbackDefaultPort = OpenAiCompressionEndpoint.parseLoopbackHttp("http://127.0.0.1/v1/")
        assertEquals(
            loopbackDefaultPort,
            OpenAiCompressionEndpoint.parseLoopbackHttp("http://127.0.0.1:80/v1"),
        )
        assertEquals(
            8080,
            OpenAiCompressionEndpoint.parseLoopbackHttp("http://[::1]:8080/v1/").effectivePort,
        )

        val rejectedPublicUrls = listOf(
            "",
            "   ",
            " https://chatgpt.com/backend-api/codex",
            "http://chatgpt.com/backend-api/codex",
            "http://127.0.0.1:8080/v1",
            "ftp://chatgpt.com/backend-api/codex",
            "https://user@chatgpt.com/backend-api/codex",
            "https://user:pass@chatgpt.com/backend-api/codex",
            "https://@chatgpt.com/backend-api/codex",
            "https://chatgpt.com/backend-api/codex?a=1",
            "https://chatgpt.com/backend-api/codex?",
            "https://chatgpt.com/backend-api/codex#frag",
            "https://chatgpt.com/backend-api/codex#",
            "https://*.chatgpt.com/backend-api/codex",
            "https://chatgpt.com/backend-api/*",
            "https://chatgpt.com/backend-api/./codex",
            "https://chatgpt.com/backend-api/../backend-api/codex",
            "https://chatgpt.com/backend-api//codex",
            "https://chatgpt.com/backend-api/codex//",
            "https://chatgpt.com/backend-api/%2e%2e/codex",
            "https://chatgpt.com/backend-api\\codex",
            "https://chatgpt.com./backend-api/codex",
            "https://chatgpt.com:/backend-api/codex",
            "https://chatgpt.com:0/backend-api/codex",
            "https://chatgpt.com:70000/backend-api/codex",
        )
        for (invalid in rejectedPublicUrls) {
            assertFailsWith<IllegalArgumentException>("Expected rejection for: $invalid") {
                OpenAiCompressionEndpoint.parse(invalid)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            OpenAiCompressionEndpoint.parseLoopbackHttp("http://example.com/v1")
        }
    }

    test("routing truth table enforces exact Codex match, rejects spoofed suffixes and non-default ports/paths, and honors precedence") {
        val availableZstd = ProbedOpenAiZstdSupport(probeNative = {})
        val unavailableZstd = ProbedOpenAiZstdSupport(probeNative = { throw UnsatisfiedLinkError() }, onUnavailable = {})

        fun decide(
            rawBaseUrl: String,
            target: ProviderTarget = ProviderTarget(rawBaseUrl, SyntheticCompressionToken, "acct_1"),
            overrides: Map<OpenAiCompressionEndpoint, OpenAiRequestCompression> = emptyMap(),
            rejected: Set<OpenAiCompressionEndpoint> = emptySet(),
            zstd: OpenAiZstdSupport = availableZstd,
        ): CompressionPolicyDecision = selectResponsesRequestCompression(
            target = target,
            overrides = overrides,
            rejectedEndpoints = rejected,
            zstdSupport = zstd,
        )

        // Built-in default: exact Codex endpoint with a non-blank chatGptAccountId
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Zstd, null),
            decide("https://CHATGPT.COM:443/backend-api/codex/"),
        )
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Zstd, null),
            decide(
                "https://chatgpt.com/backend-api/codex",
                target = ProviderTarget("https://chatgpt.com/backend-api/codex", SyntheticCompressionToken, chatGptAccountId = "acct_1"),
            ),
        )

        // Missing subscription evidence -> identity
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, null),
            decide("https://chatgpt.com/backend-api/codex", target = ProviderTarget("https://chatgpt.com/backend-api/codex", SyntheticCompressionToken)),
        )
        for (missingAccount in listOf(null, "", "   ")) {
            assertEquals(
                CompressionPolicyDecision(OpenAiRequestCompression.Identity, null),
                decide(
                    "https://chatgpt.com/backend-api/codex",
                    target = ProviderTarget("https://chatgpt.com/backend-api/codex", SyntheticCompressionToken, chatGptAccountId = missingAccount),
                ),
            )
        }

        // Spoofed suffix domains, non-default ports/paths/schemes, standard /v1, code4ai -> identity
        val nonMatchingUrls = listOf(
            "https://evil-chatgpt.com/backend-api/codex",
            "https://sub.chatgpt.com/backend-api/codex",
            "https://chatgpt.com.evil.test/backend-api/codex",
            "https://chatgpt.com:8443/backend-api/codex",
            "https://chatgpt.com/v1",
            "https://chatgpt.com/backend-api/codex/extra",
            "https://chatgpt.com/Backend-Api/codex",
            "http://chatgpt.com/backend-api/codex",
            "https://api.openai.com/v1",
            "https://code4ai.top/v1",
            "https://chatgpt.com/backend-api/codex?query=1",
        )
        for (url in nonMatchingUrls) {
            assertEquals(
                CompressionPolicyDecision(OpenAiRequestCompression.Identity, null),
                decide(
                    url,
                    target = ProviderTarget(url, SyntheticCompressionToken, chatGptAccountId = "acct_1"),
                ),
                "Expected identity for $url",
            )
        }

        // Explicit overrides take precedence over built-in default
        val relayEndpoint = OpenAiCompressionEndpoint.parse("https://code4ai.top/v1")
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Gzip, null),
            decide("https://CODE4AI.TOP:443/v1/", overrides = mapOf(relayEndpoint to OpenAiRequestCompression.Gzip)),
        )
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, null),
            decide(
                "https://chatgpt.com/backend-api/codex",
                overrides = mapOf(DefaultCodexResponsesEndpoint to OpenAiRequestCompression.Identity),
            ),
        )

        // Unavailable zstd downgrades both override and built-in default to identity with reason
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, OpenAiCompressionDowngradeReason.ZstdUnavailable),
            decide("https://chatgpt.com/backend-api/codex", zstd = unavailableZstd),
        )
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, OpenAiCompressionDowngradeReason.ZstdUnavailable),
            decide(
                "https://code4ai.top/v1",
                overrides = mapOf(relayEndpoint to OpenAiRequestCompression.Zstd),
                zstd = unavailableZstd,
            ),
        )
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Gzip, null),
            decide(
                "https://code4ai.top/v1",
                overrides = mapOf(relayEndpoint to OpenAiRequestCompression.Gzip),
                zstd = unavailableZstd,
            ),
        )

        // Rejection record takes highest precedence over explicit override and built-in default
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, OpenAiCompressionDowngradeReason.EndpointRejected),
            decide(
                "https://code4ai.top/v1",
                overrides = mapOf(relayEndpoint to OpenAiRequestCompression.Gzip),
                rejected = setOf(relayEndpoint),
            ),
        )
        assertEquals(
            CompressionPolicyDecision(OpenAiRequestCompression.Identity, OpenAiCompressionDowngradeReason.EndpointRejected),
            decide(
                "https://chatgpt.com/backend-api/codex",
                rejected = setOf(DefaultCodexResponsesEndpoint),
            ),
        )
    }

    test("prepareResponsesRequestBodyBytes drops raw buffer on smaller compressed payload and shares rawBytes otherwise") {
        val codexUrl = "https://chatgpt.com/backend-api/codex"
        val codexTarget = ProviderTarget(codexUrl, SyntheticCompressionToken, chatGptAccountId = "acct_1")
        val identityTarget = ProviderTarget("https://api.openai.com/v1", SyntheticCompressionToken)
        val compressible = ("{\"input\":\"" + "compressible-payload-".repeat(64) + "\"}").encodeToByteArray()
        val availableZstd = ProbedOpenAiZstdSupport(probeNative = {})

        // Identity shares rawBytes without copying.
        val identityPrepared = prepareResponsesRequestBodyBytes(
            rawBytes = compressible,
            target = identityTarget,
            overrides = emptyMap(),
            rejectedEndpoints = emptySet(),
            zstdSupport = availableZstd,
        )
        assertSame(compressible, identityPrepared.wireBytes)
        assertEquals(OpenAiRequestCompression.Identity, identityPrepared.sentCompression)
        assertNull(identityPrepared.downgradeReason)
        assertEquals(compressible.size.toLong(), identityPrepared.rawByteCount)
        assertEquals(compressible.size.toLong(), identityPrepared.encodedByteCount)

        // Gzip strictly smaller returns a distinct buffer that round-trips cleanly.
        val gzipPrepared = prepareResponsesRequestBodyBytes(
            rawBytes = compressible,
            target = codexTarget,
            overrides = mapOf(DefaultCodexResponsesEndpoint to OpenAiRequestCompression.Gzip),
            rejectedEndpoints = emptySet(),
            zstdSupport = availableZstd,
        )
        assertNotSame(compressible, gzipPrepared.wireBytes)
        assertEquals(OpenAiRequestCompression.Gzip, gzipPrepared.sentCompression)
        assertNull(gzipPrepared.downgradeReason)
        assertEquals(compressible.size.toLong(), gzipPrepared.rawByteCount)
        assertEquals(gzipPrepared.wireBytes.size.toLong(), gzipPrepared.encodedByteCount)
        assertTrue(gzipPrepared.encodedByteCount < gzipPrepared.rawByteCount)
        assertContentEquals(compressible, GZIPInputStream(ByteArrayInputStream(gzipPrepared.wireBytes)).use { it.readBytes() })

        // Zstd strictly smaller returns a distinct buffer that round-trips cleanly.
        val zstdPrepared = prepareResponsesRequestBodyBytes(
            rawBytes = compressible,
            target = codexTarget,
            overrides = emptyMap(),
            rejectedEndpoints = emptySet(),
            zstdSupport = availableZstd,
        )
        assertNotSame(compressible, zstdPrepared.wireBytes)
        assertEquals(OpenAiRequestCompression.Zstd, zstdPrepared.sentCompression)
        assertNull(zstdPrepared.downgradeReason)
        assertEquals(compressible.size.toLong(), zstdPrepared.rawByteCount)
        assertEquals(zstdPrepared.wireBytes.size.toLong(), zstdPrepared.encodedByteCount)
        assertTrue(zstdPrepared.encodedByteCount < zstdPrepared.rawByteCount)
        assertContentEquals(compressible, ZstdInputStream(ByteArrayInputStream(zstdPrepared.wireBytes)).use { it.readBytes() })

        // Compressed length == raw length downgrades with NotSmaller and shares rawBytes.
        val equalSizeZstd = ProbedOpenAiZstdSupport(probeNative = {}, compressFn = { bytes, _ -> bytes.copyOf() })
        val equalPrepared = prepareResponsesRequestBodyBytes(
            rawBytes = compressible,
            target = codexTarget,
            overrides = emptyMap(),
            rejectedEndpoints = emptySet(),
            zstdSupport = equalSizeZstd,
        )
        assertSame(compressible, equalPrepared.wireBytes)
        assertEquals(OpenAiRequestCompression.Identity, equalPrepared.sentCompression)
        assertEquals(OpenAiCompressionDowngradeReason.NotSmaller, equalPrepared.downgradeReason)
        assertEquals(compressible.size.toLong(), equalPrepared.rawByteCount)
        assertEquals(compressible.size.toLong(), equalPrepared.encodedByteCount)

        // Compressed length > raw length downgrades with NotSmaller and shares rawBytes.
        val tiny = "{}".encodeToByteArray()
        val largerGzipPrepared = prepareResponsesRequestBodyBytes(
            rawBytes = tiny,
            target = codexTarget,
            overrides = mapOf(DefaultCodexResponsesEndpoint to OpenAiRequestCompression.Gzip),
            rejectedEndpoints = emptySet(),
            zstdSupport = availableZstd,
        )
        assertSame(tiny, largerGzipPrepared.wireBytes)
        assertEquals(OpenAiRequestCompression.Identity, largerGzipPrepared.sentCompression)
        assertEquals(OpenAiCompressionDowngradeReason.NotSmaller, largerGzipPrepared.downgradeReason)
        assertEquals(tiny.size.toLong(), largerGzipPrepared.rawByteCount)
        assertEquals(tiny.size.toLong(), largerGzipPrepared.encodedByteCount)

        val largerZstd = ProbedOpenAiZstdSupport(probeNative = {}, compressFn = { bytes, _ -> bytes + 1 })
        val largerZstdPrepared = prepareResponsesRequestBodyBytes(
            rawBytes = tiny,
            target = codexTarget,
            overrides = emptyMap(),
            rejectedEndpoints = emptySet(),
            zstdSupport = largerZstd,
        )
        assertSame(tiny, largerZstdPrepared.wireBytes)
        assertEquals(OpenAiRequestCompression.Identity, largerZstdPrepared.sentCompression)
        assertEquals(OpenAiCompressionDowngradeReason.NotSmaller, largerZstdPrepared.downgradeReason)
        assertEquals(tiny.size.toLong(), largerZstdPrepared.rawByteCount)
        assertEquals(tiny.size.toLong(), largerZstdPrepared.encodedByteCount)

        // Empty ByteArray(0) boundary keeps zero counts and shares the original empty buffer.
        val empty = ByteArray(0)
        for ((target, overrides, expectedReason) in listOf(
            Triple(identityTarget, emptyMap(), null),
            Triple(codexTarget, mapOf(DefaultCodexResponsesEndpoint to OpenAiRequestCompression.Gzip), OpenAiCompressionDowngradeReason.NotSmaller),
            Triple(codexTarget, emptyMap<OpenAiCompressionEndpoint, OpenAiRequestCompression>(), OpenAiCompressionDowngradeReason.NotSmaller),
        )) {
            val prepared = prepareResponsesRequestBodyBytes(
                rawBytes = empty,
                target = target,
                overrides = overrides,
                rejectedEndpoints = emptySet(),
                zstdSupport = availableZstd,
            )
            assertSame(empty, prepared.wireBytes)
            assertEquals(OpenAiRequestCompression.Identity, prepared.sentCompression)
            assertEquals(expectedReason, prepared.downgradeReason)
            assertEquals(0L, prepared.rawByteCount)
            assertEquals(0L, prepared.encodedByteCount)
        }
    }
}
