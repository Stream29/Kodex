package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val v9MigrationConservationTest by testSuite {
    test("re-export after v9 drain preserves history and restores only outstanding obligations") {
        withIsolatedPostgresDatabaseSuspend(initializeSchema = false) { db ->
            val questions = """{"questions":[{"id":"q","header":"确认","question":"保留 \"café\" 与 \u4e2d 文 📬？"}]}"""
            val response = """{"answers":{"q":{"answers":["是\n保留"]}}}"""
            val answer = """{"response":$response,"answered_at":"2020-01-01T00:01:00Z"}"""
            val cancellation = """{"reason":"waiter_disconnected","cancelled_at":"2020-01-01T00:02:00Z"}"""
            val common = """"questions":$questions,"created_at":"2020-01-01T00:00:00Z""""
            val sync = """$common,"delivery_mode":"synchronous_cli""""
            val pending = """{"ask_id":3,$common,"delivery_mode":"steer_turn"}"""
            val initial = """[{"ask_id":1,$sync},{"ask_id":2,$sync},$pending]"""
            val drained = """[{"ask_id":1,$sync,"answer":$answer},{"ask_id":2,$sync,"cancelled":$cancellation},$pending]"""
            val answered = """{"type":"event_ask_user","ask_id":1,"arguments":$questions,"response":$response}"""
            val completed = """{"type":"event_subagent_completed","child_agent_id":2,"outcome":"success"}"""
            val notice = """{"type":"steer","commandId":"old-parent","events":[$completed]}"""
            db.transaction {
                createRealV9Schema(db.config.schema, readOnlyRole = null)
                exec(
                    """INSERT INTO agents (agent_id, root_agent_id, parent_agent_id, completion_status, cache_nonce,
                                          has_pending_ask, cwd_environment, cwd_path, provider_config) VALUES
                       (1, 1, NULL, NULL, 7, TRUE, '$StorageTestDaemonId', '.', '{"type":"responses","providerId":"test-provider"}'),
                       (2, 1, 1, 'success', 1, FALSE, '$StorageTestDaemonId', '.', '{"type":"responses","providerId":"test-provider"}')""",
                )
                exec("INSERT INTO sessions (root_agent_id, cwd_environment, cwd_path) VALUES (1, '$StorageTestDaemonId', '.')")
                exec(
                    """INSERT INTO schedules (root_agent_id, trigger_at, cron, description, created_at)
                       VALUES (1, '2020-01-01T01:30:00Z', '30 9 * * *', '逾期提醒', '2019-12-31T00:00:00Z')""",
                )
                exec(
                    """INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json)
                       VALUES (1, 0, 'ask_user_snapshot', '2020-01-01T00:00:00Z', '$initial')""",
                )
                exec(
                    """INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, deliver_after, created_at)
                       VALUES (1, 'old-parent', '$notice', '2020-01-01T00:00:00Z', '2020-01-01T00:00:00Z')""",
                )
            }
            db.exportV9Manifest(defaultZone = "Asia/Shanghai").assertV9Blocked(
                "undrained immediate row", "command_id='old-parent'",
                "agent 1 ask_id=1 is a pending synchronous_cli ask",
                "agent 1 ask_id=2 is a pending synchronous_cli ask",
            )

            // Model the next v9 freeze after the parent consumed its notice and both CLI waiters settled.
            db.transaction {
                exec(
                    """INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json) VALUES
                       (1, 1, 'event_subagent_completed', '2020-01-01T00:00:30Z', '$completed'),
                       (1, 2, 'event_ask_user', '2020-01-01T00:01:00Z', '$answered'),
                       (1, 3, 'ask_user_snapshot', '2020-01-01T00:02:00Z', '$drained')""",
                )
                exec("DELETE FROM pg_wakeup_outbox WHERE agent_id = 1 AND command_id = 'old-parent'")
            }
            db.exportV9Manifest(defaultZone = "Asia/Shanghai").useV9Manifest { (code, output, staging) ->
                assertEquals(0, code, output)
                val (result, log) = db.runV9ToV10Psql(staging, readOnlyRole = "")
                assertEquals(0, result, log)
            }

            // Compare the exact UTF-8 bytes, including escape spelling, without a JSON round trip.
            val history = db.transaction {
                exec(
                    """SELECT convert_to(payload_json, 'UTF8') FROM agent_commits
                       WHERE agent_id = 1 AND source_event_id IS NULL ORDER BY commit_index, ordinal""",
                ) { rows -> buildList { while (rows.next()) add(rows.getBytes(1).decodeToString(throwOnInvalidSequence = true)) } }
            }
            assertEquals(listOf(initial, completed, answered, drained), history)
            assertEquals(0L, db.scalarLongV10("SELECT count(*) FROM event_awaits"))
            assertEquals(0L, db.scalarLongV10("SELECT count(*) FROM pg_wakeup_outbox"))
            assertEquals(1L, db.scalarLongV10(
                """SELECT count(*) FROM scheduled_jobs WHERE kind = 'schedule.fire' AND job_key = '1'
                   AND spec_type = 'cron' AND cron = '30 9 * * *' AND zone_id = 'Asia/Shanghai'
                   AND fire_seq = 1 AND status = 'scheduled' AND scheduled_at = '2020-01-01T01:30:00Z'
                   AND ready_at = scheduled_at""",
            ))
            assertEquals(1L, db.scalarLongV10(
                "SELECT count(*) FROM dynamic_events WHERE event_id = 'agent:2:completed:0' AND occurred_at IS NOT NULL",
            ))
            val reopened = db.transaction { reopenAgentWithEpochInTransaction(AgentId(2)) }
            assertTrue(reopened.transitioned)
            assertEquals("agent:2:completed:1", reopened.completionEventId)
            val retry = db.transaction { reopenAgentWithEpochInTransaction(AgentId(2)) }
            assertFalse(retry.transitioned)
            assertEquals(reopened.completionEventId, retry.completionEventId)
            assertEquals(4L, db.scalarLongV10("SELECT count(*) FROM dynamic_events"))
            assertEquals(3L, db.scalarLongV10("SELECT count(*) FROM event_interests"))
            assertEquals(3L, db.scalarLongV10(
                """SELECT count(*) FROM dynamic_events JOIN event_interests USING (event_id)
                   WHERE occurred_at IS NULL AND owner_agent_id = 1 AND (
                       (event_id = 'agent:1:ask:7:3:resolved' AND owner_epoch = 7)
                       OR (event_id IN ('schedule:1:fired:1', 'agent:2:completed:1') AND owner_epoch IS NULL)
                   )""",
            ))
            assertEquals(0L, db.scalarLongV10("SELECT count(*) FROM pg_wakeup_outbox"))
        }
    }
}
