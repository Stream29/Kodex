package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstate.contract.switchCommits
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.openai.MessagePhase
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull
import kotlin.test.assertIs
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

class AcpSwitchCodecTest {
    private fun frame(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun nativePlanKeepsAllStepsOrRejectsTheWholeFrame() {
        val note = checkNotNull(frame("""{"entries":[
            {"content":"one","status":"running"},{"step":"two","status":"in_progress"},
            {"title":"three","status":"SKIPPED"},{"content":"four","status":"failed"}
        ]}""").toNativeTodoCommitOrNull())
        assertEquals("Update todo\nthree: skipped\nfour: failed", note.message)
        assertEquals(listOf(StepStatus.InProgress, StepStatus.InProgress, StepStatus.Completed, StepStatus.Completed),
            note.todo?.map { it.status })
        assertEquals(IndexEvent.NoSteer.ProgressNote("reset", todo = emptyList()),
            frame("""{"explanation":"reset","steps":[]}""").toNativeTodoCommitOrNull())
        for (bad in listOf("null", "{}", """{"step":" "}""", """{"step":"bad","status":42}""",
            """{"step":"bad","status":"unknown"}""")) {
            assertNull(frame("""{"plan":[{"step":"valid"},$bad]}""").toNativeTodoCommitOrNull())
        }
    }

    @Test
    fun splitToolInputAndBarePlanAreOneAdjacentMirrorOnly() {
        val start = frame("""{"name":"update_steps","kind":"edit","rawInput":{"steps":[{"title":"one"}]}}""")
        val end = JsonObject(start + frame("""{"status":"completed"}"""))
        assertTrue(end.isNativePlanTool())
        assertFalse(frame("""{"title":"update_plan"}""").isNativePlanTool())
        val note = checkNotNull(end.getValue("rawInput").jsonObject.toNativeTodoCommitOrNull())
        val bare = checkNotNull(frame("""{"entries":[{"content":"one","status":"pending"}]}""").toNativeTodoCommitOrNull())
        val mirrors = NativeTodoMirrors()
        assertTrue(mirrors.accept(bare, false, null))
        assertFalse(mirrors.accept(note, true, "id"))
        assertTrue(mirrors.accept(note, true, "id2"))
        assertTrue(mirrors.accept(note, true, "id3"))
        mirrors.reset()
        assertTrue(mirrors.accept(bare, false, null))
    }

    @Test
    fun nativeToolFramesCacheUntilSuccessAndNeverApplyFailedOrMalformedUpdates() = runTest {
        val outputs = mutableListOf<IndexEvent.NoSteer.ProgressNote>()
        var cached: JsonObject? = null
        suspend fun receive(frame: JsonObject, status: String): Boolean {
            val merged = JsonObject(cached.orEmpty() + frame)
            return merged.handleNativePlanTool(status, cache = { cached = merged }, complete = {
                outputs += it
                cached = null
            })
        }
        val named = frame("""{"name":"update_plan","kind":"execute","args":{"plan":[]}}""")
        assertTrue(receive(named, "pending"))
        assertTrue(receive(frame("{}"), "in_progress"))
        assertTrue(outputs.isEmpty())
        assertTrue(receive(frame("{}"), "completed"))
        assertNull(cached)
        assertEquals(emptyList(), outputs.single().todo)
        assertFalse(receive(frame("{}"), "completed"))
        assertFalse(receive(named, "failed"))
        assertFalse(receive(frame("""{"name":"update_steps","args":{"steps":[null]}}"""), "completed"))
        assertEquals(1, outputs.size)
        assertTrue(receive(named, "completed"))
        assertEquals(2, outputs.size)
        assertTrue(receive(named, "running"))
        assertFalse(receive(frame("{}"), "cancelled"))
        assertEquals(2, outputs.size)
    }

    @Test
    fun malformedAndFailedPlanToolsStayDiagnosticFactsEvenWithExecutionKind() {
        val call = frame("""{"name":"update_plan","kind":"execute","rawInput":{"command":"echo","plan":[{}]},
            "rawOutput":{"message":"remote failure"}}""")
        val tool = AcpToolProjection("id", call)
        val failed = assertIs<StableAcpToolCall>(tool.completed("failed"))
        assertEquals("failed", failed.status)
        assertTrue("remote failure" in failed.summary.orEmpty())
        val malformed = assertIs<StableAcpToolCall>(tool.completed("completed"))
        assertEquals(call["rawInput"], malformed.rawInput)
        assertTrue("todo unchanged" in malformed.summary.orEmpty())
    }

    @Test
    fun summaryKeepsClearSeparateFromOldPlans() {
        val old = IndexEvent.NoSteer.PlanUpdate(UpdatePlanArgs(plan = listOf(PlanItemArg("obsolete", StepStatus.Pending))))
        val clear = IndexEvent.NoSteer.ProgressNote("clear", todo = emptyList())
        val summary = AcpSwitchCodec.summaryCheckpoint(listOf(
            CompactionPoint.Native(encryptedContent = "native", retainedItems = listOf(old)), old, clear, user("keep"),
        ), listOf(clear))
        assertEquals("User: keep", summary.summary)
        assertEquals(listOf(clear), summary.retainedItems)
    }

    @Test
    fun switchCodecOnlyReusesAnAcpCursorMatchingTheTargetBinding() {
        val source = acpSettings()
        val id = (source.runner as AgentRunnerSettings.Acp).providerConfig.clientConfigId
        val cursor = Continuation.Acp(id, source.cwd, "external", 8L)
        assertTrue(AcpSwitchCodec.canReuseContinuation(source, cursor, source))
        val target = source.copy(cwd = source.cwd.copy(path = "/elsewhere"))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target))
        val plan = AcpSwitchCodec.switchCommits(source, target, emptyList(), HistoryPosition(10L, 1), cursor, true)
        assertFalse(plan.continuationReused)
        assertEquals(listOf(target, Continuation.Invalid("switch_llm", 8L), Resume()), plan.commits)
    }

    @Test
    fun coldStartIsBoundedAndIncludesAllWorkEvents() = runTest {
        val storage = InMemoryKodexAgentStorage(acpSettings())
        val (_, start) = storage.beginTurn()
        val index = storage.commitIfAt(start.revertClock, start.turnClock, start.mainTrackIndex,
            listOf(assistant("answer"), Continuation.Invalid("switch_llm", 1L)))
        val inbound = listOf(Work.Event.DynamicEventObserved("signal", "observed"), Work.Event.AwaitTimedOut())
        storage.commitIfAt(start.revertClock, start.turnClock, index, inbound)
        assertEquals(index, storage.acpHistoryUpperBound(storage.currentMainTrackFrontier()))
        assertEquals(2, formatSteerAsPromptParts(inbound).size)
    }
}

private fun acpSettings() = KodexAgentSettings(
    cwd = AgentCwd("env-1", "/repo"),
    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp")),
)
private fun user(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))

private fun assistant(text: String) = AssistantMessage.Final(listOf(ContentItem.OutputText(text)), phase = MessagePhase.FinalAnswer)
