package io.github.stream29.kodex.probe
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.*
val probeInvariantsTest by testSuite {
    test("probe status, 30s staleness, redis 256MiB and capacity stat") {
        assertEquals(503, parseStatusLine("HTTP/1.1 503 Service Unavailable"))
        assertTrue("kodex_probe_up{endpoint=\"/healthz\"} 0\n" in renderProbeMetrics(mapOf("/healthz" to ProbeSample(10L, 1.0, 503, 0.1), "/readyz" to ProbeSample(1L, 1.0, 200, 0.2)), 12L, 5L).also { assertFalse("/readyz" in it) })
        assertTrue(resolveRedisHost("redis.kodex-rehearsal.svc.cluster.local", null) == "redis.kodex-rehearsal.svc.cluster.local" && runCatching { resolveRedisHost(null, null) }.isFailure && parseRedisInfo("used_memory:10\r\nmaxmemory:268435456\r\n", "rejected_connections:0\r\nevicted_keys:0\r\ntotal_commands_processed:1\r\n", "used_cpu_user_main_thread:0.1\r\nused_cpu_sys_main_thread:0.2\r\n", "errorstat_OOM:count=7\r\n")["oom_errors_total"] == "7" && "kodex_capacity_fs_total_bytes 8192\n" in parseCapacityStat("4096 2 1 10 5\n", 1.0) && runCatching { parseRedisInfo("used_memory:1\r\nmaxmemory:1\r\n", "", "", "") }.isFailure)
    }
}
