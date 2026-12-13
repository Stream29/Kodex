package io.github.stream29.kodex.scheduler.contract

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toJavaLocalDateTime
import kotlinx.datetime.toJavaZoneId
import java.time.ZoneOffset
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

internal actual fun cronTimeRules(zone: TimeZone): CronTimeRules {
    val rules = zone.toJavaZoneId().rules
    return object : CronTimeRules {
        override fun earliest(wall: LocalDateTime): Instant =
            wall.toJavaLocalDateTime().toInstant(ZoneOffset.MAX).toKotlinInstant()

        override fun latest(wall: LocalDateTime): Instant =
            wall.toJavaLocalDateTime().toInstant(ZoneOffset.MIN).toKotlinInstant()

        override fun instants(wall: LocalDateTime): List<Instant> {
            val local = wall.toJavaLocalDateTime()
            return rules.getValidOffsets(local).map { local.toInstant(it).toKotlinInstant() }
        }
    }
}
