package io.github.stream29.kodex.cli.history

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.app.history.contract.AgentHistoryLoadState
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemState as Note
import io.github.stream29.kodex.app.history.contract.item.MessageCommitHistoryItemViewModel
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
    test("notes retain their snapshots across disclosure, retry, group expansion and revert") {
        withTimeout(10.seconds) {
            val storage = HistoryTestBinding().storage
            val steps = listOf(PlanItemArg("Review", StepStatus.InProgress))
            val work = StableWebSearchCall(ResponseItem.WebSearchCall(status = "completed"))
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("start"))))
            storage.appendMessageCommit("nested", todo = steps)
            storage.commit(StableUserMessage(listOf(ContentItem.InputText("seal"))))
            storage.appendMessageCommit("with work", todo = steps)
            storage.commit(work)
            storage.appendMessageCommit("plain")
            storage.appendMessageCommit("cleared", todo = emptyList())
            val tail = storage.appendMessageCommit("latest", todo = steps)
            val projection = object : HistoryProjectionPort by storage.projection {
                var failOnce = true
                override suspend fun read(query: AgentHistoryQuery): AgentHistoryResult {
                    if (query is AgentHistoryQuery.MessageWork && failOnce) {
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
                val notes = items.filterIsInstance<MessageCommitHistoryItemViewModel>()
                assertEquals(listOf(steps, emptyList(), null, steps), notes.map { it.todo })
                notes.take(3).forEach { assertIs<Note.Leaf>(it.state.value) }
                val sealed = notes.last()
                assertIs<Note.Collapsed>(sealed.state.value)
                sealed.toggle()
                sealed.state.first { it is Note.Failed }
                assertEquals(steps, sealed.todo)
                sealed.toggle()
                sealed.state.first { it is Note.Expanded }
                assertEquals(steps, sealed.todo)

                val group = items.filterIsInstance<WorkGroupHistoryItemViewModel>().single()
                group.expand()
                val expanded = group.state.first { it is WorkGroupHistoryItemState.Expanded } as WorkGroupHistoryItemState.Expanded
                val child = assertIs<MessageCommitHistoryItemViewModel>(expanded.children.single())
                assertIs<Note.Leaf>(child.state.value)
                assertEquals(steps, child.todo)

                storage.commit(work)
                notes.first().state.first { it is Note.Open && it.committedWorkCount == 1 }
                assertEquals(steps, notes.first().todo)
                storage.revert(tail.index)
                val reverted = model.historyItems.first {
                    it.size > 0 && (it.peek(0) as? MessageCommitHistoryItemViewModel)?.message == "cleared"
                }
                val latest = assertIs<MessageCommitHistoryItemViewModel>(reverted.peek(0))
                assertIs<Note.Leaf>(latest.state.value)
                assertEquals(emptyList(), latest.todo)
            } finally {
                model.close()
            }
        }
    }
}
