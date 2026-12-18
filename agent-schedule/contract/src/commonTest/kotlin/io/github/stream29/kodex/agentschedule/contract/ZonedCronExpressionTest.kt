package io.github.stream29.kodex.agentschedule.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val zonedCronExpressionTest by testSuite {
    test("canonical cron preserves the explicit region or offset") {
        for (zone in listOf("Asia/Shanghai", "America/New_York", "UTC", "+08:00", "Z")) {
            val parsed = parseZonedCron("  CRON_TZ=$zone\t0  9 * * 1-5  ")
            assertEquals(zone, parsed.zoneId)
            assertEquals("0 9 * * 1-5", parsed.cron.value)
            assertEquals("CRON_TZ=$zone 0 9 * * 1-5", formatZonedCron(parsed.zoneId, parsed.cron.value))
        }
    }

    test("require a zone prefix and exactly five valid fields") {
        for (raw in listOf("", "0 9 * * *", "UTC 0 9 * * *", "CRON_TZ=UTC 0 9 * *",
            "CRON_TZ=UTC 0 0 9 * * *", "CRON_TZ=UTC 60 9 * * *")) {
            assertFailsWith<IllegalArgumentException>(raw) { parseZonedCron(raw) }
        }
    }

    test("reject host-dependent and control-character zone IDs") {
        for (zone in listOf("", "localtime", "posixrules", "Factory", "posix/UTC", "right/Asia/Shanghai", "UT\u0000C", "U\u007fTC")) {
            assertFailsWith<IllegalArgumentException>(zone) { parseZonedCron("CRON_TZ=$zone 0 9 * * *") }
        }
    }
}
