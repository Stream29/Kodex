package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.app.history.contract.item.NoticeHistoryItemViewModel
import io.github.stream29.kodex.app.history.contract.item.WorkEventHistoryItemViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.WorkGroupHistoryItemViewModel
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

val messageTodoHistoryTest by testSuite {
    test("notes split work groups and retain their snapshots across retry, expansion and revert") {
        withTimeout(10.seconds) {
            val storage = HistoryTestBinding().storage
            val steps = listOf(PlanItemArg("Review", StepStatus.InProgress))
            val work = StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("start"))))
            storage.appendMessageCommit("first", todo = steps)
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("seal"))))
            storage.appendMessageCommit("with work", todo = steps)
            storage.commit(work)
            storage.appendMessageCommit("plain")
            storage.appendMessageCommit("cleared", todo = emptyList())
            val tail = storage.appendMessageCommit("latest", todo = steps)
            val projection = object : HistoryProjectionPort by storage.projection {
                var failOnce = true
                override suspend fun read(query: AgentHistoryQuery): AgentHistoryResult {
                    if (query is AgentHistoryQuery.Group && failOnce) {
                        failOnce = false
                        error("action load failed")
                    }
                    return storage.projection.read(query)
                }
            }
            val model = createAgentHistoryViewModel(AgentHistorySource(projection), supervisorChildScope(), MutableStateFlow(false))
            try {
                model.loadState.first { it == AgentHistoryLoadState.Ready }
                val window = model.historyItems.value
                val items = List(window.size) { window.peek(it) }
                val notes = items.filterIsInstance<NoticeHistoryItemViewModel>().map { it.event }
                assertEquals(listOf(steps, emptyList(), null, steps, steps), notes.map { (it as IndexEvent.NoSteer.ProgressNote).todo })
                val group = items.filterIsInstance<WorkGroupHistoryItemViewModel>().single()
                group.expand()
                group.state.first { it is WorkGroupHistoryItemState.Failed }
                group.expand()
                val expanded = group.state.first { it is WorkGroupHistoryItemState.Expanded } as WorkGroupHistoryItemState.Expanded
                assertEquals(1, expanded.children.size)

                val events = listOf(
                    StableTerminalExitedEvent(1, "Build", "build", 0),
                    Work.Event.DynamicEventObserved("example", "Observed"),
                    Work.Event.AwaitTimedOut(eventIds = listOf("example")),
                )
                val index = storage.commit(events)
                val open = model.historyItems.first { it.size > 0 && it.peek(0) is WorkGroupHistoryItemViewModel }
                assertEquals(3, assertIs<WorkGroupHistoryItemViewModel>(open.peek(0)).itemCount)
                storage.commit(IndexEvent.NoSteer.FailureNotice("Failed"))
                val sealed = model.historyItems.first { it.size == window.size + 2 }
                val sealedGroup = assertIs<WorkGroupHistoryItemViewModel>(sealed.peek(1))
                sealedGroup.expand()
                val children = sealedGroup.state.first { it is WorkGroupHistoryItemState.Expanded } as WorkGroupHistoryItemState.Expanded
                assertEquals(events.asReversed(), children.children.map { assertIs<WorkEventHistoryItemViewModel>(it).event })
                assertEquals(listOf(2, 1, 0), children.childKeys.map { it.partIndex })
                assertEquals(listOf(index), children.childKeys.map { it.commitIndex }.distinct())
                storage.revert(tail.commitIndex)
                val reverted = model.historyItems.first { it.generation != window.generation && it.size > 0 }
                val latest = assertIs<NoticeHistoryItemViewModel>(reverted.peek(0))
                assertEquals(emptyList(), assertIs<IndexEvent.NoSteer.ProgressNote>(latest.event).todo)
            } finally {
                model.close()
            }
        }
    }
}
