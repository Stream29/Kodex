package io.github.stream29.kodex.scheduler.contract

import kotlinx.datetime.FixedOffsetTimeZone
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlin.time.Instant

internal actual fun cronTimeRules(zone: TimeZone): CronTimeRules {
    require(zone is FixedOffsetTimeZone) { "Named-zone Cron evaluation requires the JVM." }
    val offset = zone.offset
    return object : CronTimeRules {
        override fun earliest(wall: LocalDateTime): Instant = wall.toInstant(offset)
        override fun latest(wall: LocalDateTime): Instant = wall.toInstant(offset)
        override fun instants(wall: LocalDateTime): List<Instant> = listOf(wall.toInstant(offset))
    }
}
