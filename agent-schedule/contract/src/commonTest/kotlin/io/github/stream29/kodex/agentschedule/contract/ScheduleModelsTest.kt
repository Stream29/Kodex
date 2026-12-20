@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentschedule.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val TimerRecord =
    """{"schedule_id":1,"agent_id":7,"trigger_at":"2026-12-06T00:01:00Z","cron":null,"description":"wake","message":"check inbox","enabled":true,"created_at":"2026-12-06T00:00:00Z"}"""

val scheduleModelsTest by testSuite {
    val json = Json { encodeDefaults = true }
    val serializer = ScheduleRecord.serializer()

    test("schedule records keep the numeric agent_id JSON shape even when encoding defaults") {
        val record = json.decodeFromString(serializer, TimerRecord.replace("\"enabled\":true,", ""))
        assertEquals(AgentId(7), record.agentId)
        val large = record.copy(scheduleId = Int.MAX_VALUE + 1L)
        assertEquals(large, json.decodeFromString(serializer, json.encodeToString(serializer, large)))
        assertTrue(record.enabled)
        assertEquals(json.parseToJsonElement(TimerRecord), json.parseToJsonElement(json.encodeToString(serializer, record)))
    }

    test("a paused recurring schedule has no trigger time and carries its zone in cron") {
        val raw = """{"schedule_id":1,"agent_id":7,"cron":"CRON_TZ=UTC 0 9 * * *","description":"wake","message":"check inbox","enabled":false,"created_at":"2026-12-06T00:00:00Z"}"""
        val record = Json.decodeFromString(serializer, raw)
        assertNull(record.triggerAt)
        assertEquals(Json.parseToJsonElement(raw), Json.encodeToJsonElement(serializer, record))
    }

    test("schedule records reject an ACP session ID in place of agent_id") {
        val acpRecord = TimerRecord.replace("\"agent_id\":7,", "\"acp_session_id\":7,")
        assertFailsWith<SerializationException> { json.decodeFromString(serializer, acpRecord) }
    }

    test("schedule records reject an extra ACP session ID or a missing agent_id") {
        for (invalid in listOf(
            TimerRecord.replace("\"agent_id\":7,", "\"agent_id\":7,\"acp_session_id\":7,"),
            TimerRecord.replace("\"agent_id\":7,", ""),
        )) {
            assertFailsWith<SerializationException> { json.decodeFromString(serializer, invalid) }
        }
    }
}
