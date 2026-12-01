package io.github.stream29.kodex.utils.stream.redis

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.stream.StreamEntry
import io.github.stream29.kodex.utils.stream.test.StreamServiceTestFixture
import io.github.stream29.kodex.utils.stream.test.streamServiceContractTests
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private fun testSetting(envName: String, propName: String): String? =
    System.getProperty(propName)?.takeIf { it.isNotBlank() }
        ?: System.getenv(envName)?.takeIf { it.isNotBlank() }

private val plainRedisUri: String?
    get() = testSetting("KODEX_TEST_REDIS_URI", "kodex.test.redis.uri")

private val plainRedisPassword: String?
    get() = testSetting("KODEX_TEST_REDIS_PASSWORD", "kodex.test.redis.password")

private val tlsRedisUri: String?
    get() = testSetting("KODEX_TEST_REDIS_TLS_URI", "kodex.test.redis.tls.uri")

private val tlsRedisPassword: String?
    get() = testSetting("KODEX_TEST_REDIS_TLS_PASSWORD", "kodex.test.redis.tls.password")

private val tlsRedisCaPath: String?
    get() = testSetting("KODEX_TEST_REDIS_TLS_CA_PATH", "kodex.test.redis.tls.caPath")

private val tlsRedisWrongCaPath: String?
    get() = testSetting("KODEX_TEST_REDIS_TLS_WRONG_CA_PATH", "kodex.test.redis.tls.wrongCaPath")

private fun uniquePrefix(): String = "kodex:test:${UUID.randomUUID()}:"

val redisStreamConfigTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("config validates URI and block timeout") {
        assertFailsWith<IllegalArgumentException> { RedisStreamConfig(uri = "   ") }
        assertFailsWith<IllegalArgumentException> {
            RedisStreamConfig(uri = "redis://127.0.0.1:6379", readBlockTimeoutMillis = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            RedisStreamConfig(uri = "redis://127.0.0.1:6379", readBlockTimeoutMillis = -5)
        }
    }

    test("toString redacts embedded URI credentials, query password, explicit credentials, and truststore password") {
        val uriConfig = RedisStreamConfig(
            uri = "redis://alice:super-secret@127.0.0.1:6379/0",
            username = "bob-acl",
            password = "explicit-secret",
            tls = RedisTlsConfig(
                caCertificatePath = "/tmp/ca.pem",
                trustStorePath = "/tmp/trust.p12",
                trustStorePassword = "store-secret",
            ),
        )
        val rendered = uriConfig.toString()
        assertFalse(rendered.contains("alice"), rendered)
        assertFalse(rendered.contains("super-secret"), rendered)
        assertFalse(rendered.contains("bob-acl"), rendered)
        assertFalse(rendered.contains("explicit-secret"), rendered)
        assertFalse(rendered.contains("store-secret"), rendered)
        assertTrue(rendered.contains("redis://***@127.0.0.1:6379/0"), rendered)

        val queryConfig = RedisStreamConfig(
            uri = "rediss://:pass@with@at@127.0.0.1:6380/0?password=query-secret&clientName=kodex",
        )
        val renderedQuery = queryConfig.toString()
        assertFalse(renderedQuery.contains("pass@with@at"), renderedQuery)
        assertFalse(renderedQuery.contains("query-secret"), renderedQuery)
        assertTrue(renderedQuery.contains("rediss://***@127.0.0.1:6380/0?password=***&clientName=kodex"), renderedQuery)
    }
}

val redisStreamServiceContractTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    val uri = plainRedisUri
    if (uri != null) {
        streamServiceContractTests {
            val service = RedisStreamService(
                RedisStreamConfig(
                    uri = uri,
                    keyPrefix = uniquePrefix(),
                    password = plainRedisPassword,
                    readBlockTimeoutMillis = 500L,
                ),
            )
            StreamServiceTestFixture(service = service, close = { service.close() })
        }

        test("cross-instance delete and create wake remote blocked readers promptly and closed service rejects calls") {
            withTimeout(15.seconds) {
                val prefix = uniquePrefix()
                val readerService = RedisStreamService(
                    RedisStreamConfig(
                        uri = uri,
                        keyPrefix = prefix,
                        password = plainRedisPassword,
                        readBlockTimeoutMillis = 5_000L,
                    ),
                )
                val writerService = RedisStreamService(
                    RedisStreamConfig(
                        uri = uri,
                        keyPrefix = prefix,
                        password = plainRedisPassword,
                        readBlockTimeoutMillis = 5_000L,
                    ),
                )
                try {
                    val firstId = writerService.append("shared", byteArrayOf(10, 20))
                    val ready = CompletableDeferred<Unit>()
                    val seen = mutableListOf<StreamEntry>()
                    val blockedReader = async {
                        readerService.read("shared").collect { entry ->
                            seen += entry
                            if (entry.id == firstId) ready.complete(Unit)
                        }
                    }
                    ready.await()

                    // Remote writer deletes stream; blocked reader must wake promptly (< 5s timeout).
                    writerService.delete("shared")
                    withTimeout(3.seconds) {
                        blockedReader.await()
                    }
                    assertEquals(listOf(StreamEntry(firstId, byteArrayOf(10, 20))), seen)
                } finally {
                    readerService.close()
                    writerService.close()
                }

                assertFailsWith<IllegalStateException> { readerService.exists("shared") }
                assertFailsWith<IllegalStateException> { readerService.append("shared", byteArrayOf(1)) }
                assertFailsWith<IllegalStateException> { readerService.read("shared").toList() }
            }
        }

        test("batched XRANGE and XREAD replay and live-tail >200 entries in exact order") {
            withTimeout(15.seconds) {
                val service = RedisStreamService(
                    RedisStreamConfig(
                        uri = uri,
                        keyPrefix = uniquePrefix(),
                        password = plainRedisPassword,
                        readBlockTimeoutMillis = 500L,
                    ),
                )
                try {
                    val expectedReplay = (0 until 150).map { idx ->
                        val payload = "batch-entry-$idx".encodeToByteArray()
                        val id = service.append("batched", payload)
                        StreamEntry(id, payload)
                    }
                    val liveStarted = CompletableDeferred<Unit>()
                    val liveCollector = async {
                        val collected = ArrayList<StreamEntry>(220)
                        service.read("batched").collect { entry ->
                            collected.add(entry)
                            if (collected.size == 150) {
                                liveStarted.complete(Unit)
                            }
                        }
                        collected
                    }
                    liveStarted.await()

                    val expectedLiveTail = (150 until 220).map { idx ->
                        val payload = "batch-entry-$idx".encodeToByteArray()
                        val id = service.append("batched", payload)
                        StreamEntry(id, payload)
                    }
                    service.complete("batched")

                    val allExpected = expectedReplay + expectedLiveTail
                    assertEquals(allExpected, liveCollector.await())
                    assertEquals(allExpected, service.read("batched").toList())
                } finally {
                    service.close()
                }
            }
        }
    } else {
        test("plain Redis contract suite skipped when KODEX_TEST_REDIS_URI is unset") {
            assertTrue(true)
        }
    }
}

val redisStreamServiceTlsTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    val uri = tlsRedisUri
    val caPath = tlsRedisCaPath
    if (uri != null && caPath != null) {
        streamServiceContractTests {
            val service = RedisStreamService(
                RedisStreamConfig(
                    uri = uri,
                    keyPrefix = uniquePrefix(),
                    password = tlsRedisPassword,
                    tls = RedisTlsConfig(
                        caCertificatePath = caPath,
                        verifyPeer = true,
                    ),
                    readBlockTimeoutMillis = 500L,
                ),
            )
            StreamServiceTestFixture(service = service, close = { service.close() })
        }

        test("rediss rejects server certificate when configured with wrong CA") {
            val wrongCa = checkNotNull(tlsRedisWrongCaPath) {
                "KODEX_TEST_REDIS_TLS_WRONG_CA_PATH must be set alongside KODEX_TEST_REDIS_TLS_URI."
            }
            val service = RedisStreamService(
                RedisStreamConfig(
                    uri = uri,
                    keyPrefix = uniquePrefix(),
                    password = tlsRedisPassword,
                    tls = RedisTlsConfig(
                        caCertificatePath = wrongCa,
                        verifyPeer = true,
                    ),
                ),
            )
            try {
                withTimeout(10.seconds) {
                    assertFailsWith<Exception> {
                        service.exists("tls-reject")
                    }
                }
            } finally {
                service.close()
            }
        }

        test("rediss allows insecure dev mode when verifyPeer is false") {
            val service = RedisStreamService(
                RedisStreamConfig(
                    uri = uri,
                    keyPrefix = uniquePrefix(),
                    password = tlsRedisPassword,
                    tls = RedisTlsConfig(verifyPeer = false),
                ),
            )
            try {
                withTimeout(10.seconds) {
                    val id = service.append("dev-tls", byteArrayOf(42))
                    service.complete("dev-tls")
                    assertEquals(listOf(StreamEntry(id, byteArrayOf(42))), service.read("dev-tls").toList())
                }
            } finally {
                service.close()
            }
        }
    } else {
        test("TLS Redis contract suite skipped when KODEX_TEST_REDIS_TLS_URI is unset") {
            assertTrue(true)
        }
    }
}
