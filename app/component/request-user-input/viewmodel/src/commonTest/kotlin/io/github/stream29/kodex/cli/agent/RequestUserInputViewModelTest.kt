package io.github.stream29.kodex.cli.agent

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.app.agent.contract.AskUserTrackSnapshot
import io.github.stream29.kodex.app.agent.contract.RequestUserInputDependencies
import io.github.stream29.kodex.app.agent.contract.RequestUserInputState
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

val requestUserInputViewModelTest by testSuite {
    test("answered entries and removal both withdraw drafts at epoch zero") {
        withTimeout(5_000) {
            val entry = AskUserEntry(
                AskId(1), RequestUserInputArgs(listOf(RequestUserInputQuestion("q", "Title", "Question"))),
                createdAt = Instant.DISTANT_PAST,
            )
            fun snapshot(vararg entries: AskUserEntry) = AskUserTrackSnapshot(RevertClock(0), Snapshot.AskUser(entries.toList()))
            val updates = MutableStateFlow(snapshot(entry))
            val model = createRequestUserInputViewModel(object : RequestUserInputDependencies {
                override val askUserUpdates = updates
                override suspend fun submitAnswer(askId: AskId, expectedEpoch: RevertClock, response: RequestUserInputResponse): AskUserEntry =
                    error("Projection cannot submit an answer")
            }, this)
            try {
                val pending = assertIs<RequestUserInputState.Pending>(model.state.first { it is RequestUserInputState.Pending })
                assertEquals(RevertClock(0), pending.expectedEpoch)
                assertTrue(model.updateFreeForm(entry.askId, "q", "draft"))
                val answered = entry.copy(answer = AskUserAnswer(RequestUserInputResponse(emptyMap()), Instant.DISTANT_PAST))
                updates.value = snapshot(answered)
                model.state.first { it == RequestUserInputState.Idle }
                val next = entry.copy(askId = AskId(2))
                updates.value = snapshot(answered, next)
                val fresh = assertIs<RequestUserInputState.Pending>(model.state.first { it is RequestUserInputState.Pending })
                assertEquals(next.askId, fresh.askId)
                assertTrue(fresh.answers.isEmpty())
                updates.value = snapshot(answered)
                model.state.first { it == RequestUserInputState.Idle }
                assertFalse(model.updateFreeForm(next.askId, "q", "late"))
            } finally {
                model.close()
            }
        }
    }
}
