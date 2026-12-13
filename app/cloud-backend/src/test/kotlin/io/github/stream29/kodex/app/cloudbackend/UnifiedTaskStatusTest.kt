package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import kotlin.test.assertEquals

val unifiedTaskStatusTest by testSuite {
    test("pending reply outranks running, which outranks waiting for an event, which outranks error") {
        assertEquals(TaskSessionStatus.AwaitingReply, taskStatus(true, true, true, true))
        assertEquals(TaskSessionStatus.AwaitingReply, taskStatus(true, false, false, true))
        assertEquals(TaskSessionStatus.Running, taskStatus(false, true, true, true))
        assertEquals(TaskSessionStatus.AwaitingEvent, taskStatus(false, false, true, true))
        assertEquals(TaskSessionStatus.Error, taskStatus(false, false, false, true))
        assertEquals(TaskSessionStatus.Idle, taskStatus(false, false, false, false))
    }
}
