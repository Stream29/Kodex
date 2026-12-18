package io.github.stream29.kodex.agentschedule.contract

import io.github.stream29.kodex.scheduler.contract.CronExpression

public data class ZonedCronExpression(public val zoneId: String, public val cron: CronExpression)

private const val ZonePrefix = "CRON_TZ="
private val FieldSeparator = Regex("\\s+")

/** Checks syntax on all targets. The scheduler also resolves the zone against its JVM timezone database. */
public fun parseZonedCron(raw: String): ZonedCronExpression {
    val parts = raw.trim().split(FieldSeparator)
    require(parts.size == 6 && parts.first().startsWith(ZonePrefix)) {
        "Expected a time zone and five cron fields, e.g. CRON_TZ=Asia/Shanghai 0 9 * * 1-5"
    }
    val zone = parts.first().removePrefix(ZonePrefix)
    require(
        zone.isNotBlank() && zone.none { it.isISOControl() || it.isWhitespace() } &&
            zone != "localtime" && zone != "posixrules" && zone != "Factory" &&
            !zone.startsWith("posix/") && !zone.startsWith("right/"),
    ) { "Invalid CRON_TZ time zone." }
    return ZonedCronExpression(zone, CronExpression(parts.drop(1).joinToString(" ")))
}

public fun formatZonedCron(zoneId: String, cronFiveField: String): String = "$ZonePrefix$zoneId $cronFiveField"
