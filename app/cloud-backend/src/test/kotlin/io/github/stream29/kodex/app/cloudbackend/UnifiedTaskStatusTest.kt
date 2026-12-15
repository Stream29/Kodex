package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import kotlin.test.assertEquals

val unifiedTaskStatusTest by testSuite {
    test("pending reply outranks running, which outranks waiting for an event, which outranks error") {
        assertEquals(TaskSessionStatus.AwaitingReply, TaskSessionStatus.fromFacts(true, true, true, true))
        assertEquals(TaskSessionStatus.AwaitingReply, TaskSessionStatus.fromFacts(true, false, false, true))
        assertEquals(TaskSessionStatus.Running, TaskSessionStatus.fromFacts(false, true, true, true))
        assertEquals(TaskSessionStatus.AwaitingEvent, TaskSessionStatus.fromFacts(false, false, true, true))
        assertEquals(TaskSessionStatus.Error, TaskSessionStatus.fromFacts(false, false, false, true))
        assertEquals(TaskSessionStatus.Idle, TaskSessionStatus.fromFacts(false, false, false, false))
    }
}
