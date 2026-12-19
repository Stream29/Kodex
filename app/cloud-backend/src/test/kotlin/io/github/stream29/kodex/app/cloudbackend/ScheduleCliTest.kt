package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentschedule.ScheduleService
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleStore
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleTargetGuard
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleWakeupPort
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.cli.server.core.CliCoreBackend
import io.github.stream29.kodex.cli.server.core.CliScheduleDeleteOutput
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun ScheduleService.cli(files: Map<String, String> = emptyMap()) = object : CliCoreBackend by unusedPorts {
    override suspend fun createSchedule(agentId: AgentId, trigger: ScheduleTriggerSpec, description: String, message: String) =
        create(agentId, trigger, description, message)

    override suspend fun listSchedules(agentId: AgentId) = list(agentId)

    override suspend fun updateSchedule(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec?,
        description: String?,
        message: String?,
        enabled: Boolean?,
    ) = update(scheduleId, trigger, description, message, enabled)

    override suspend fun deleteSchedule(scheduleId: Long) = delete(scheduleId)
}.engine(files)

val postgresScheduleCliTest by testSuite(
    testConfig = if (System.getenv("KODEX_TEST_PG_DATABASE") == null) TestConfig.disable() else TestConfig,
) {
    test("schedule commands preserve messages, pause and resume cron, and order enabled and paused schedules") {
        withAgentTree { db, _, root, _ ->
            coroutineScope {
                PostgresScheduleStore(db, scope = this).use { store ->
                    val schedules = ScheduleService(store, PostgresScheduleTargetGuard(db), PostgresScheduleWakeupPort(db))
                    val message = "  Read mail\nand summarize.\n"
                    val cli = schedules.cli(mapOf("blank" to " \n", "message" to message, "tab" to "\t"))
                    suspend fun command(vararg args: String, exit: Int = 0) =
                        cli.runCliText("schedule", *args, caller = root, exit = exit)
                    suspend fun edit(id: Long, vararg args: String) =
                        Json.decodeFromString<ScheduleRecord>(command("update", "$id", *args))
                    suspend fun timer(year: Int) = Json.decodeFromString<ScheduleRecord>(
                        command("create", "--agent=$root", "--description=timer", "--message=ping", "--at=$year-01-01T00:00:00Z"),
                    )
                    suspend fun ids() = Json.decodeFromString<List<ScheduleRecord>>(command("list")).map { it.scheduleId }

                    val cron = "--cron=CRON_TZ=Asia/Shanghai   0 9 * * 1-5"
                    command("create", "--description=inbox", "--file=blank", cron, exit = 2)
                    val created = Json.decodeFromString<ScheduleRecord>(
                        command("create", "--description=inbox", "--file=message", cron),
                    )
                    val id = created.scheduleId
                    assertEquals(root, created.agentId)
                    assertEquals("inbox", created.description)
                    assertEquals(message, created.message)
                    assertEquals("CRON_TZ=Asia/Shanghai 0 9 * * 1-5", created.cron)
                    assertTrue(created.enabled)
                    assertNotNull(created.triggerAt)
                    assertEquals(created, schedules.get(id))

                    val paused = edit(id, "--enabled=false")
                    assertEquals(created.copy(enabled = false, triggerAt = null), paused)
                    command("update", "$id", "--file=tab", exit = 2)
                    val edited = edit(id, "--message=Read reports")
                    assertEquals(paused.copy(message = "Read reports"), edited)
                    val late = timer(2090).scheduleId
                    val first = timer(2080).scheduleId
                    val second = timer(2080).scheduleId
                    assertEquals(listOf(first, second, late, id), ids())
                    edit(late, "--enabled=false")
                    assertEquals(listOf(first, second, id, late), ids())
                    val resumed = edit(id, "--enabled=true")
                    assertNotNull(resumed.triggerAt)
                    assertEquals(edited.copy(enabled = true, triggerAt = resumed.triggerAt), resumed)

                    assertEquals(CliScheduleDeleteOutput(late, true), Json.decodeFromString<CliScheduleDeleteOutput>(command("delete", "$late")))
                    assertNull(schedules.get(late))
                    command("delete", "$id")
                    assertEquals(listOf(first, second), ids())
                }
            }
        }
    }

    test("schedule creation rejects child agents and archived roots") {
        withAgentTree { db, sessions, root, child ->
            coroutineScope {
                PostgresScheduleStore(db, scope = this).use { store ->
                    val schedules = ScheduleService(store, PostgresScheduleTargetGuard(db), PostgresScheduleWakeupPort(db))
                    val cli = schedules.cli()
                    suspend fun create(target: AgentId, exit: Int) = cli.runCliText(
                        "schedule", "create", "--agent=$target", "--description=timer", "--message=ping",
                        "--delay-seconds=60", exit = exit,
                    )
                    assertTrue("INVALID_SCHEDULE" in create(child, exit = 1))
                    sessions.archiveSession(root)
                    // The repository-backed port exposes the rejection before the RPC service maps it.
                    val archived = assertFailsWith<IllegalArgumentException> { create(root, exit = 1) }
                    assertTrue("Unarchive" in archived.message.orEmpty())
                    assertTrue(schedules.listAllRecords().isEmpty())
                }
            }
        }
    }
}
