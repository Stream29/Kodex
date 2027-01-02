package io.github.stream29.kodex.integrationtest
import de.infix.testBalloon.framework.core.testSuite
import java.nio.file.Path
import java.time.Instant
import kotlin.test.*
val integrationTestInvariants by testSuite {
    test("enforces fixed kodex_test db without url leak, redis db0, tmp root, pure gates, and thresholds") {
        assertTrue(parseLocalPgUrl("jdbc:postgresql://127.0.0.1:5432/kodex_test").db == "kodex_test" && parseLocalRedisUrl("redis://127.0.0.1:16379/0", null).port == 16379)
        val badPg = listOf("jdbc:postgresql://u:s3cr3t@127.0.0.1:5432/kodex", "jdbc:postgresql://u:s3cr3t@127.0.0.1:5432/bad space", "jdbc:postgresql://10.0.0.5:5432/kodex_test", "jdbc:postgresql://127.0.0.1:5432/other_test", "jdbc:postgresql://127.0.0.1:5432/kodex_test?currentSchema=public")
        for (u in badPg) assertFalse("s3cr3t" in (assertFailsWith<IllegalArgumentException> { parseLocalPgUrl(u) }.message ?: ""))
        val badRedis = listOf("redis://127.0.0.1/0", "redis://localhost:16379/0", "redis://u:s3cr3t@127.0.0.1:16379/1", "redis://u:s3cr3t@127.0.0.1:16379/bad space")
        for (u in badRedis) assertFalse("s3cr3t" in (assertFailsWith<IllegalArgumentException> { parseLocalRedisUrl(u, null) }.message ?: ""))
        assertTrue(runCatching { checkNotUnderTmp(Path.of("/tmp/kodex-it")) }.exceptionOrNull() is IllegalArgumentException && runCatching { validateRoles("maint", "maint", "ro") }.exceptionOrNull() is IllegalArgumentException)
        Instant.ofEpochSecond(1_000L).let { t0 -> assertTrue(remMs(t0.plusSeconds(10), 5_000L, t0) == 5_000L && runCatching { remMs(t0.minusSeconds(1), 5_000L, t0) }.exceptionOrNull() is IllegalStateException) }
        assertTrue(canCleanRedis(true, true, true, "# Keyspace\ndb0:keys=1\n") && !canCleanRedis(false, true, true, "# Keyspace\ndb0:keys=1\n") && !canCleanRedis(true, true, false, "# Keyspace\ndb0:keys=1\n") && !canCleanRedis(true, true, true, "# Keyspace\ndb0:keys=1\ndb1:keys=1\n"))
        assertTrue(redisKeyspaceDbs("# Keyspace\ndb0:keys=1\ndb2:keys=2\n") == setOf("db0", "db2") && canCleanAfterReap(false, true) && !canCleanAfterReap(true, true) && !canCleanAfterReap(false, false))
        assertTrue(evaluateAutoCompactThresholds(4000, 90, 1200, 400, 0, 1800, 1, 600) && !evaluateAutoCompactThresholds(4000, 90, 1200, 400, 1, 1800, 1, 600))
        assertTrue(evaluateAutoCompactThresholds(10000, 90, 6000, 3000, 0, 6800, 1, 2500) && !evaluateAutoCompactThresholds(10000, 90, 6000, 3000, 0, 9500, 1, 2500))
    }
}
