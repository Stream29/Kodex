package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchReplayInput
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNull
import kotlin.test.assertIs
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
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
        assertTrue(note.acpNative)
        assertEquals("Update todo\nthree: skipped\nfour: failed", note.message)
        assertEquals(listOf(StepStatus.InProgress, StepStatus.InProgress, StepStatus.Completed, StepStatus.Completed),
            note.todo?.map { it.status })
        assertEquals(StableMessageCommit("reset", todo = emptyList(), acpNative = true),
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
        val outputs = mutableListOf<StableMessageCommit>()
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
        val old = StableAcpPlanUpdate(UpdatePlanArgs(plan = listOf(PlanItemArg("obsolete", StepStatus.Pending))))
        val clear = StableMessageCommit("clear", todo = emptyList(), acpNative = true)
        val summary = AcpSwitchCodec.summaryCheckpoint(listOf(
            StableContextCompaction(encryptedContent = "native", retainedItems = listOf(old)), old, clear, user("keep"),
        ), listOf(clear))
        assertEquals("User: keep", summary.summary)
        assertEquals(listOf(clear), summary.retainedItems)
    }

    @Test
    fun switchCodecOnlyReusesAnAcpCursorMatchingTheTargetBinding() = runTest {
        val source = acpSettings()
        val cursor = ContinuationCursor.Acp("acp", source.cwd, "ext-current")
        val target = SwitchLlmRequest(source.cwd, AgentProviderConfig.Acp("acp", mapOf("model" to "new")))
        assertTrue(AcpSwitchCodec.canReuseContinuation(source, cursor, target))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source.copy(cwd = source.cwd.copy(path = "/unrelated")), cursor, target))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target.copy(providerConfig = AgentProviderConfig.Acp("different"))))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target.copy(cwd = source.cwd.copy(path = "/different"))))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target.copy(cwd = source.cwd.copy(environmentId = "different"))))

        val responses = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("other"))
        assertFalse(AcpSwitchCodec.canReuseContinuation(source, cursor, target.copy(providerConfig = responses)))
        assertFalse(AcpSwitchCodec.canReuseContinuation(
            source.copy(runner = AgentRunnerSettings.fresh(responses)),
            ContinuationCursor.Responses("test-provider", OpenAiModelId("other"), source.cwd, previousResponseId = "resp-old"),
            target,
        ))
    }

    @Test
    fun switchCodecAcceptsOpaqueAndLongHistoryWithoutCompaction() = runTest {
        val source = acpSettings()
        val target = SwitchLlmRequest(source.cwd.copy(path = "/new-target"), AgentProviderConfig.Acp("acp"))
        val user = user("Keep the requirements")
        val opaque = StableContextCompaction(encryptedContent = "source-only", retainedItems = listOf(user))
        val observedTool = StableAcpToolCall("remote", "Check status", status = "completed")
        val window = listOf(opaque, observedTool)
        val targetSettings = KodexAgentSettings(cwd = target.cwd, runner = AgentRunnerSettings.fresh(target.providerConfig))
        for (history in listOf(listOf(user, assistant("Plain reply")), window, listOf(user("x".repeat(20_000))))) {
            assertEquals(false, (AcpSwitchCodec.validateReplay(SwitchReplayInput(history), target, targetSettings, nativeCheckpointProviderId = "source") as SwitchReplaySelection).continuationReused)
        }
    }
}

private fun acpSettings() = KodexAgentSettings(
    cwd = AgentCwd("env-1", "/repo"),
    runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp")),
)
private fun user(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))

private fun assistant(text: String) = StableAssistantMessage(listOf(ContentItem.OutputText(text)), phase = MessagePhase.FinalAnswer)
