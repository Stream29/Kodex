package io.github.stream29.kodex.utils.redis

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse

val redisUtilsTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("redactRedisUri redacts credentials in userinfo and query params") {
        assertEquals(
            "redis://***@localhost:6379/0",
            redactRedisUri("redis://user:secret@localhost:6379/0"),
        )
        assertEquals(
            "rediss://***@redis.example.com:6380?password=***&timeout=5s",
            redactRedisUri("rediss://admin:pw@redis.example.com:6380?password=topsecret&timeout=5s"),
        )
        val cfg = RedisConnectionConfig(
            uri = "rediss://user:superpass@host:6380",
            username = "alice",
            password = "secret",
            tls = RedisTlsConfig(trustStorePassword = "store-secret"),
        )
        val text = cfg.toString()
        assertFalse(text.contains("superpass"))
        assertFalse(text.contains("alice"))
        assertFalse(text.contains("secret"))
        assertFalse(text.contains("store-secret"))
    }

    // Independent fixed digests for exactly these UTF-8 bytes (no trailing newline).
    test("RedisLuaScript agrees with the ASCII SHA-1 vector") {
        assertEquals("e0e1f9fabfc9d4800c877a703b823ac0578ff8db", RedisLuaScript("return 1").sha1)
    }

    test("RedisLuaScript agrees with the Unicode UTF-8 SHA-1 vector") {
        assertEquals("8bf0b9c25445d0c9e09e354378f9640b22da991e", RedisLuaScript("return \"你好🙂\"").sha1)
    }
}
