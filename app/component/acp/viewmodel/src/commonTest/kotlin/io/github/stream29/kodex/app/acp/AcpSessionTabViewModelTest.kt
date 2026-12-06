@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.app.acp

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpActiveToolCall
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.acp.contract.AcpEventType
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpQuestion
import io.github.stream29.kodex.acp.contract.AcpReadView
import io.github.stream29.kodex.acp.contract.AcpRunningPhase
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpSessionStreamEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val acpSessionTabViewModelTest by testSuite {
    test("follows both live text keys and clears both when the session becomes idle") {
        runTest {
            val business = FakeAcpBusiness()
            val message = MutableSharedFlow<String>()
            val thought = MutableSharedFlow<String>()
            val running = testRunning.copy(activeTextKey = "message", activeThoughtKey = "thought")
            business.sessions[testSessionId] = acpSession().copy(state = running)
            business.textStream = mapOf("message" to message, "thought" to thought)::getValue
            createAcpSessionTabViewModel(this, business, testSessionId).use { vm ->
                runCurrent()
                message.emit("Hello")
                thought.emit("Let me")
                message.emit(" world")
                thought.emit(" check")
                runCurrent()
                assertEquals("Hello world", vm.state.value.liveMessageText)
                assertEquals("Let me check", vm.state.value.liveThoughtText)

                val cancelling = running.copy(phase = AcpRunningPhase.Cancelling)
                business.events.emit(AcpSessionStreamEvent.StateChanged(cancelling, true, -1, 0))
                runCurrent()
                assertEquals("Hello world", vm.state.value.liveMessageText)
                assertEquals("Let me check", vm.state.value.liveThoughtText)

                business.events.emit(AcpSessionStreamEvent.StateChanged(AcpSessionStateValue.Idle, true, -1, 0))
                runCurrent()
                assertEquals("", vm.state.value.liveMessageText)
                assertEquals("", vm.state.value.liveThoughtText)
                assertEquals(0, message.subscriptionCount.value)
                assertEquals(0, thought.subscriptionCount.value)
            }
        }
    }

    test("retired text stays cleared as history arrives while a replacement key is streaming") {
        runTest {
            val business = FakeAcpBusiness()
            val message = MutableSharedFlow<String>()
            val thought = MutableSharedFlow<String>()
            val replacement = MutableSharedFlow<String>()
            val running = testRunning.copy(activeTextKey = "message", activeThoughtKey = "thought")
            business.textStream = mapOf("message" to message, "thought" to thought, "replacement" to replacement)::getValue
            createAcpSessionTabViewModel(this, business, testSessionId).use { vm ->
                runCurrent()
                business.events.emit(AcpSessionStreamEvent.StateChanged(running, true, -1, 0))
                runCurrent()
                message.emit("Old message")
                thought.emit("Old thought")
                runCurrent()

                val rotated = running.copy(activeTextKey = "replacement", activeThoughtKey = null)
                business.events.emit(AcpSessionStreamEvent.StateChanged(rotated, true, -1, 0))
                runCurrent()
                assertEquals("", vm.state.value.liveMessageText)
                assertEquals("", vm.state.value.liveThoughtText)
                assertEquals(0, message.subscriptionCount.value)
                assertEquals(0, thought.subscriptionCount.value)
                replacement.emit("New message")

                business.events.emit(AcpSessionStreamEvent.RecordAppended(
                    acpRecord(0, AcpEventType.AgentMessage, """{"text":"Old message"}"""),
                ))
                business.events.emit(AcpSessionStreamEvent.RecordAppended(
                    acpRecord(1, AcpEventType.AgentThought, """{"text":"Old thought"}"""),
                ))
                runCurrent()
                assertEquals(listOf(0, 1), vm.state.value.timeline.map { it.seq })
                assertEquals("New message", vm.state.value.liveMessageText)
                assertEquals("", vm.state.value.liveThoughtText)
            }
            runCurrent()
            assertEquals(0, replacement.subscriptionCount.value)
        }
    }

    test("running state preserves active tool calls separately from persisted history") {
        runTest {
            val business = FakeAcpBusiness()
            val calls = listOf(
                AcpActiveToolCall("read", "Read project", "in_progress", "read", "src/Main.kt"),
                AcpActiveToolCall("check", "Run checks", "pending"),
            )
            val running = testRunning.copy(activeToolCalls = calls)
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                business.events.emit(AcpSessionStreamEvent.StateChanged(running, true, -1, 0))
                runCurrent()
                assertEquals(calls, assertIs<AcpSessionStateValue.Running>(vm.state.value.session?.state).activeToolCalls)
                assertTrue(vm.state.value.timeline.isEmpty())
            }
        }
    }

    test("projects persisted timestamps, structured tool actions, and turn boundaries") {
        fun record(seq: Int, type: AcpEventType, payload: String, millis: Long) =
            acpRecord(seq, type, payload).copy(createdAt = Instant.fromEpochMilliseconds(millis))

        val records = listOf(
            record(0, AcpEventType.UserMessage, """{"text":"Inspect the project"}""", 0),
            record(1, AcpEventType.AgentThought, """{"text":"Check the sources"}""", 6_400),
            record(2, AcpEventType.ToolCall, """{
                "title":"Read source","name":"read_file","kind":"read","status":"completed",
                "locations":[{"path":"src/Main.kt","line":8}],
                "rawInput":{"limit":12},"content":[{"type":"content","content":{"type":"text","text":"Source excerpt"}}]
            }""", 16_500),
            record(3, AcpEventType.ConfigOptionUpdate, "{}", 17_000),
            record(4, AcpEventType.ToolCall, """{
                "name":"terminal","kind":"execute","status":"failed","args":{"command":"gradle check"},
                "rawOutput":{"exitCode":1}
            }""", 17_420),
            record(5, AcpEventType.Plan, """{"entries":[{"content":"Run checks","status":"in_progress"}]}""", 18_420),
            record(6, AcpEventType.AgentMessage, """{"text":"Checks finished"}""", 91_000),
            record(7, AcpEventType.TurnFinished, """{"stopReason":"end_turn"}""", 92_000),
            record(8, AcpEventType.UserMessage, """{"text":"Try again"}""", 15_327_000),
            record(9, AcpEventType.Error, """{"message":"Interrupted"}""", 15_327_000),
            record(10, AcpEventType.TurnFinished, """{"stopReason":"cancelled"}""", 15_329_000),
            record(11, AcpEventType.TurnFinished, "{malformed", 15_330_000),
        )
        val timeline = projectAcpTimeline(records)
        assertEquals(listOf(0, 1, 2, 5, 6, 7, 8, 9, 10, 11), timeline.map { it.seq })
        assertEquals(timeline.map { records[it.seq].createdAt }, timeline.map { it.createdAt })
        assertEquals(
            listOf(null, "+6.4s", "+10.1s", "+1s", "+1m 13s", null, "+4h 13m 55s", "+0s", null, null),
            timeline.map { it.elapsedLabel },
        )
        val (read, run) = assertIs<AcpTimelineItem.ToolGroup>(timeline[2]).actions
        assertEquals(listOf(records[2].createdAt, records[4].createdAt), listOf(read.createdAt, run.createdAt))
        assertEquals(listOf("+10.1s", "+920ms"), listOf(read.elapsedLabel, run.elapsedLabel))
        assertEquals("read_file", read.toolName)
        assertEquals("read", read.kind)
        assertEquals("src/Main.kt:8", read.inputSummary)
        val readDetails = requireNotNull(read.detailJson)
        assertTrue("\n    \"rawInput\"" in readDetails && "\"limit\": 12" in readDetails)
        assertTrue("\"locations\"" in readDetails && "Source excerpt" in readDetails)
        assertEquals("gradle check", run.inputSummary)
        assertTrue("\"exitCode\": 1" in requireNotNull(run.detailJson))
        assertEquals(listOf(AcpPlanEntry("Run checks", "in_progress")), assertIs<AcpTimelineItem.Plan>(timeline[3]).entries)
        assertEquals(AcpTimelineItem.TurnDivider(7, "Worked for 1m 32s", "end_turn", records[7].createdAt), timeline[5])
        assertEquals(AcpTimelineItem.TurnDivider(10, "Cancelled", "cancelled", records[10].createdAt), timeline[8])
        assertEquals(AcpTimelineItem.TurnDivider(11, "Turn finished", null, records[11].createdAt), timeline[9])
    }

    test("loads the last 100 full records and merges snapshots, replay and live updates") {
        runTest {
            val business = FakeAcpBusiness()
            business.records += (0..99).map { acpRecord(it, AcpEventType.UsageUpdate, "{}") }
            business.records += listOf(
                acpRecord(100, AcpEventType.UserMessage, """{"parts":[{"type":"text","text":"Prompt"},{"type":"image"}]}"""),
                acpRecord(101, AcpEventType.AgentThought, """{"text":"Thought"}"""),
                acpRecord(102, AcpEventType.ToolCall, """{"title":"Read","status":"completed"}"""),
                acpRecord(103, AcpEventType.ConfigOptionUpdate, "{}"),
                acpRecord(104, AcpEventType.ToolCall, """{"name":"List","status":"failed"}"""),
                acpRecord(105, AcpEventType.Plan, """{"entries":[{"content":"Run checks","status":"pending"}]}"""),
            )
            business.sessions[testSessionId] = acpSession().copy(latestSeq = 105)
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                assertEquals(listOf(testSessionId), business.sessionReads)
                assertEquals(FakeAcpBusiness.Read(testSessionId, 5, null, 100, AcpReadView.Full), business.reads.single())
                assertEquals(testSessionId, business.subscriptions.single().first)
                assertEquals(105, business.subscriptions.single().second)
                val group = assertIs<AcpTimelineItem.ToolGroup>(vm.state.value.timeline[2])
                assertEquals(listOf(
                    AcpTimelineItem.User(100, "Prompt", 1, testTime),
                    AcpTimelineItem.Thought(101, "Thought", testTime, "+0s"),
                    AcpTimelineItem.ToolGroup(102, group.actions, testTime, "+0s"),
                    AcpTimelineItem.Plan(105, listOf(AcpPlanEntry("Run checks", "pending")), testTime, "+0s"),
                ), vm.state.value.timeline)
                assertEquals(listOf(102, 104), group.actions.map { it.seq })
                assertEquals(listOf("Read", "List"), group.actions.map { it.title })
                assertEquals(listOf("completed", "failed"), group.actions.map { it.status })

                val assistant = acpRecord(106, AcpEventType.AgentMessage, """{"text":"Done"}""")
                val error = acpRecord(107, AcpEventType.Error, """{"message":"Disconnected"}""")
                business.records += listOf(assistant, error)
                val snapshot = acpSession().copy(title = "Live title", latestSeq = 107)
                business.events.emit(AcpSessionStreamEvent.Snapshot(snapshot))
                business.events.emit(AcpSessionStreamEvent.RecordAppended(assistant))
                business.events.emit(AcpSessionStreamEvent.RecordAppended(error))
                val config = snapshot.configOptions.map { it.copy(currentValue = "other") }
                val usage = AcpContextUsage(25, 100)
                business.events.emit(AcpSessionStreamEvent.StateChanged(testRunning, true, 107, 2, config, usage))
                runCurrent()
                assertEquals(105, business.reads.last().afterSeq)
                assertEquals(listOf(
                    AcpTimelineItem.Assistant(106, "Done", testTime, "+0s"),
                    AcpTimelineItem.Error(107, "Disconnected", testTime, "+0s"),
                ), vm.state.value.timeline.takeLast(2))
                assertEquals(snapshot.copy(state = testRunning, pendingInputCount = 2, configOptions = config, usage = usage),
                    vm.state.value.session)
                assertEquals(AcpStreamStatus.Live, vm.state.value.streamStatus)
                assertTrue(business.submitted.isEmpty())
            }
            runCurrent()
            assertEquals(0, business.events.subscriptionCount.value)
            assertTrue(business.stopped.isEmpty())
        }
    }

    test("reconnects at the consumed cursor and fills an out-of-order record before displaying it") {
        runTest {
            val business = FakeAcpBusiness()
            val firstStream = Channel<AcpSessionStreamEvent>(Channel.UNLIMITED)
            business.stream = { if (business.subscriptions.size == 1) firstStream.receiveAsFlow() else business.events }
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                val first = acpRecord(0, AcpEventType.AgentMessage, """{"text":"First"}""")
                business.records += first
                firstStream.send(AcpSessionStreamEvent.RecordAppended(first))
                runCurrent()
                vm.setDraftText("Stay on the tab")
                firstStream.close(IllegalStateException("connection lost"))
                runCurrent()
                assertEquals(AcpStreamStatus.Reconnecting, vm.state.value.streamStatus)
                assertEquals("connection lost", vm.state.value.streamError)

                advanceTimeBy(1_000)
                runCurrent()
                assertEquals(listOf<Int?>(-1, 0), business.subscriptions.map { it.second })
                val second = acpRecord(1, AcpEventType.AgentMessage, """{"text":"Second"}""")
                val third = acpRecord(2, AcpEventType.AgentMessage, """{"text":"Third"}""")
                business.records += listOf(second, third)
                business.events.emit(AcpSessionStreamEvent.RecordAppended(third))
                business.events.emit(AcpSessionStreamEvent.RecordAppended(second))
                runCurrent()
                assertEquals(listOf(0, 1, 2), vm.state.value.timeline.map { it.seq })
                assertEquals("Stay on the tab", vm.state.value.draft.text)
                assertEquals(AcpStreamStatus.Live, vm.state.value.streamStatus)
                assertNull(vm.state.value.streamError)
            }
        }
    }

    test("routes normal prompts and current answers through submit; rejects a stale answer callback") {
        runTest {
            val business = FakeAcpBusiness()
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                vm.setDraftText("Hello")
                val image = AcpPromptPart.Image("aW1hZ2U=", "image/png")
                vm.setDraftImages(listOf(image))
                vm.submitPrompt(vm.state.value.draft.revision)
                runCurrent()
                assertEquals(FakeAcpBusiness.Submission(testSessionId, listOf(AcpPromptPart.Text("Hello"), image),
                    answer = false, queued = false), business.submitted.single())
                assertEquals("", vm.state.value.draft.text)
                assertTrue(vm.state.value.draft.images.isEmpty())
                assertEquals(testRunning, vm.state.value.session?.state)

                val question = AcpSessionStateValue.AwaitingAnswer(listOf(AcpQuestion("Continue?", listOf("Yes", "No"))))
                business.sessions[testSessionId] = acpSession().copy(state = question, pendingInputCount = 3)
                business.events.emit(AcpSessionStreamEvent.StateChanged(question, true, -1, 3))
                runCurrent()
                vm.setDraftText("Yes")
                val answerRevision = vm.state.value.draft.revision
                vm.submitPrompt(answerRevision)
                runCurrent()
                assertEquals(1, business.submitted.size)
                vm.submitPrompt(answerRevision, question)
                runCurrent()
                assertEquals(FakeAcpBusiness.Submission(testSessionId, listOf(AcpPromptPart.Text("Yes")),
                    answer = true, queued = false), business.submitted.last())
                assertEquals(3, vm.state.value.session?.pendingInputCount)
                vm.setDraftText("Don't send as a new prompt")
                vm.submitPrompt(vm.state.value.draft.revision, question)
                runCurrent()
                assertEquals(2, business.submitted.size)
                assertEquals(testRunning, vm.state.value.session?.state)
            }
        }
    }

    test("keeps edits and a newer stream state while a prompt receipt is in flight") {
        runTest {
            val business = FakeAcpBusiness()
            val gate = CompletableDeferred<Unit>()
            business.submitGate = gate
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                vm.setDraftText("Send me")
                vm.submitPrompt(vm.state.value.draft.revision)
                runCurrent()
                assertTrue(vm.state.value.submitting)
                vm.setDraftText("New local edit")
                business.events.emit(AcpSessionStreamEvent.StateChanged(testRunning, true, -1, 0))
                business.events.emit(AcpSessionStreamEvent.StateChanged(AcpSessionStateValue.Idle, true, -1, 0))
                runCurrent()
                gate.complete(Unit)
                runCurrent()
                assertEquals(AcpSessionStateValue.Idle, vm.state.value.session?.state)
                assertEquals("New local edit", vm.state.value.draft.text)
                assertFalse(vm.state.value.submitting)

                business.submitFailure = IllegalStateException("submit failed")
                vm.submitPrompt(vm.state.value.draft.revision)
                runCurrent()
                assertEquals("submit failed", vm.state.value.actionError)
                assertEquals("New local edit", vm.state.value.draft.text)
            }
        }
    }

    test("stops the bound session and applies schema-driven config, rename and archive receipts") {
        runTest {
            val business = FakeAcpBusiness()
            business.sessions[testSessionId] = acpSession().copy(state = testRunning)
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                vm.stopSession()
                vm.stopSession()
                runCurrent()
                assertEquals(listOf(testSessionId), business.stopped)
                val cancelling = testRunning.copy(phase = AcpRunningPhase.Cancelling)
                business.events.emit(AcpSessionStreamEvent.StateChanged(cancelling, true, -1, 0))
                runCurrent()
                vm.stopSession()
                runCurrent()
                assertEquals(listOf(testSessionId), business.stopped)

                for (id in listOf("model", "mode", "thought_level")) {
                    vm.setSessionConfig(id, "unknown")
                    runCurrent()
                    vm.setSessionConfig(id, "other")
                    runCurrent()
                }
                assertEquals(listOf("model", "mode", "thought_level").map { Triple(testSessionId, it, "other") },
                    business.configChanges)
                vm.renameSession("Renamed")
                vm.setArchived(true)
                runCurrent()
                val updated = checkNotNull(vm.state.value.session)
                assertTrue(updated.configOptions.all { it.currentValue == "other" })
                assertEquals("Renamed", updated.title)
                assertTrue(updated.archived)
                assertEquals(cancelling, updated.state)
                assertEquals(listOf(testSessionId to "Renamed"), business.renames)
                assertEquals(listOf(testSessionId to true), business.archives)
            }
        }
    }

    test("renews session keep-alive on open and every 20 seconds until closed, tolerating transient failures") {
        runTest {
            val business = FakeAcpBusiness()
            business.keepAliveFailure = IllegalStateException("temporary")
            createAcpSessionTabViewModel(backgroundScope, business, testSessionId).use { vm ->
                runCurrent()
                assertEquals(listOf(testSessionId), business.keepAlives)
                assertNull(vm.state.value.actionError)
                assertNull(vm.state.value.streamError)

                business.keepAliveFailure = null
                advanceTimeBy(20_000)
                runCurrent()
                assertEquals(listOf(testSessionId, testSessionId), business.keepAlives)

                advanceTimeBy(20_000)
                runCurrent()
                assertEquals(listOf(testSessionId, testSessionId, testSessionId), business.keepAlives)
            }
            advanceTimeBy(40_000)
            runCurrent()
            assertEquals(3, business.keepAlives.size)
        }
    }
}
