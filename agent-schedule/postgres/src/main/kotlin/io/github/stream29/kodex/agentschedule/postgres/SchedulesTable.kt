package io.github.stream29.kodex.agentschedule.postgres

import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.eventbus.postgres.instantWithTimeZone
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table

/** Durable schedule configuration and delivery sequence, independent of the active L0 job. */
internal object SchedulesTable : Table("schedules") {
    val scheduleId = long("schedule_id").autoIncrement()
    val rootAgentId = integer("root_agent_id").references(AgentsTable.agentId, onDelete = ReferenceOption.CASCADE)
    val description = text("description")
    val createdAt = instantWithTimeZone("created_at")
    val message = text("message")
    val enabled = bool("enabled").default(true)
    val triggerKind = text("trigger_kind")
    val triggerAt = instantWithTimeZone("trigger_at").nullable()
    val cron = text("cron").nullable()
    val zoneId = text("zone_id").nullable()
    val fireSeq = long("fire_seq").default(0L)
    val version = long("version")

    override val primaryKey: PrimaryKey = PrimaryKey(scheduleId)
}
