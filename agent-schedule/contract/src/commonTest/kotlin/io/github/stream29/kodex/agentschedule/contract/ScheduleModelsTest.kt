@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentschedule.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private const val LegacyRecord =
    """{"schedule_id":1,"agent_id":7,"trigger_at":"2026-12-06T00:01:00Z","cron":null,"description":"wake","created_at":"2026-12-06T00:00:00Z"}"""

val scheduleModelsTest by testSuite {
    val json = Json { encodeDefaults = true }
    val serializer = ScheduleRecord.serializer()

    test("schedule records keep the numeric agent_id JSON shape even when encoding defaults") {
        val record = json.decodeFromString(serializer, LegacyRecord)
        assertEquals(AgentId(7), record.agentId)
        assertEquals(json.parseToJsonElement(LegacyRecord), json.parseToJsonElement(json.encodeToString(serializer, record)))
    }

    test("schedule records reject an ACP session ID in place of agent_id") {
        val acpRecord = LegacyRecord.replace("\"agent_id\":7,", "\"acp_session_id\":7,")
        assertFailsWith<SerializationException> { json.decodeFromString(serializer, acpRecord) }
    }

    test("schedule records reject an extra ACP session ID or a missing agent_id") {
        for (invalid in listOf(
            LegacyRecord.replace("\"agent_id\":7,", "\"agent_id\":7,\"acp_session_id\":7,"),
            LegacyRecord.replace("\"agent_id\":7,", ""),
        )) {
            assertFailsWith<SerializationException> { json.decodeFromString(serializer, invalid) }
        }
    }
}
