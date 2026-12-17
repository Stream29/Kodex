package io.github.stream29.kodex.acp.backend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.WebSearchAction
import io.github.stream29.kodex.utils.applypatch.AddFileHunk
import io.github.stream29.kodex.utils.applypatch.UpdateFileHunk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AcpLlmProviderStreamingNormalizationTest {
    @Test
    fun sessionInfoUpdateDoesNotChangeStoredSettings() = runTest {
        val host = seededHost("ext-live")
        val name = host.storage.getSettingsAt(host.storage.latestIndex()).name
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"session_info_update","title":"Ignored ACP title"}""")
            answer(prompt, "Done")
        })
        withProvider(host, { wire }) { provider ->
            assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Work"))))
            assertEquals(name, host.storage.getSettingsAt(host.storage.latestIndex()).name)
            assertTrue(host.history().none { it is StableError })
        }
    }

    @Test
    fun inProgressAskNeverPublishesAToolRowAndFollowingAssistantTextIsPreserved() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"ask","name":"ask_question","status":"in_progress"}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"ask","status":"in_progress","args":{"questions":[{"id":"q1","question":"Ship now?","options":["yes","no"]}]}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"ask","name":"ask_question","status":"in_progress","args":{"questions":[{"id":"q1","question":"Ship now?","options":["yes","no"]}]}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"ask","status":"completed"}""")
            update(prompt.sid, """{"sessionUpdate":"assistant_message","content":{"text":"Ship now? \n"}}""")
            complete(prompt, "end_turn")
        })
        withProvider(host, { wire }) { provider ->
            assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Use tools"))))
            val commits = host.history()
            val ask = host.storage.getAskUsersAt(host.storage.latestIndex()).single()
            assertEquals("q1", ask.questions.questions.single().id)
            assertEquals(AskUserDeliveryMode.SteerTurn, ask.deliveryMode)
            assertTrue(commits.none { it is StableAcpToolCall || it is UnstableSnapshot })
            assertEquals(listOf(ContentItem.OutputText("Ship now? \n")), commits.filterIsInstance<StableAssistantMessage>().single().content)
        }

        val reconnect = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"ask","status":"completed"}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"ask","name":"ask_question","status":"pending","args":{"questions":[{"id":"q1","question":"Ship now?","options":["yes","no"]}]}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"new-ask","name":"ask_question","status":"pending","args":{"questions":[{"id":"q1","question":"Ship now?","options":["yes","no"]}]}}""")
            answer(prompt, "Still waiting")
        })
        withProvider(host, { reconnect }) { provider ->
            assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Continue"))))
            val asks = host.storage.getAskUsersAt(host.storage.latestIndex())
            assertEquals(listOf(AskUserSource.AcpNative("ext-live", "ask"), AskUserSource.AcpNative("ext-live", "new-ask")), asks.map { it.source })
            assertEquals(asks.first().questions, asks.last().questions)
            assertTrue(host.history().none { it is StableAcpToolCall || it is UnstableSnapshot })
        }
    }

    @Test
    fun nativeAskCreationUsesOnlyTheParallelTrackAndDoesNotPreemptThePrompt() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire()
        withProvider(host, { wire }) { provider ->
            val running = async { request(provider, host, host.accept(user("Work"))) }
            val prompt = wire.prompts.receive()
            val before = host.currentFrontier()
            wire.update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"ask","name":"ask_question","status":"pending","args":{"questions":[{"id":"q1","question":"Ship now?"}]}}""")
            runCurrent()
            assertEquals(before, host.currentFrontier())
            assertEquals(AskUserDeliveryMode.SteerTurn, host.storage.getAskUsersAt(host.storage.latestIndex()).single().deliveryMode)
            assertTrue(wire.cancellations.isEmpty())
            wire.answer(prompt, "Done")
            assertEquals(RequestFinish.Finish, running.await())
        }
    }

    @Test
    fun oneTypedStreamKeepsTextAndThoughtInWireOrderButNeverPublishesTools() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"agent_thought_chunk","content":{"text":"Thinking"}}""")
            update(prompt.sid, """{"sessionUpdate":"agent_message_chunk","content":{"text":"Working"}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"remote","title":"Observe","status":"in_progress"}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"remote","status":"completed"}""")
            answer(prompt, "Done")
        })
        withProvider(host, { wire }) { provider ->
            assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Work"))))
            val stream = host.outputs.single()
            assertEquals(
                listOf("Thinking", "Working", "Done"),
                stream.mapNotNull { event ->
                    when (event) {
                        is AgentStreamEvent.ReasoningDelta -> event.delta
                        is AgentStreamEvent.TextDelta -> event.delta
                        else -> null
                    }
                },
            )
            assertEquals(3, stream.count { it == AgentStreamEvent.PartEnded })
            assertTrue(stream.none { it is AgentStreamEvent.ToolCallStarted || it is AgentStreamEvent.ToolStatusChanged })
            val history = host.history()
            assertEquals(listOf(MessagePhase.Commentary, MessagePhase.FinalAnswer), history.filterIsInstance<StableAssistantMessage>().map { it.phase })
            assertEquals("remote", history.filterIsInstance<StableAcpToolCall>().single().toolCallId)
        }
    }

    @Test
    fun completingAnOverlappingToolSettlesOnlyThatCallAndTurnEndRetiresTheOrphanBeforeFinalAnswer() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire()
        withProvider(host, { wire }) { provider ->
            val running = async { request(provider, host, host.accept(user("Run two tools"))) }
            val prompt = wire.prompts.receive()
            suspend fun pendingIds() = host.storage.getUnstableAtOrNull(host.storage.latestIndex())
                .orEmpty().map { assertIs<PendingAcpToolCall>(it).toolCallId }

            wire.update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"A","title":"First command","status":"in_progress"}""")
            wire.update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"B","title":"Second command","status":"pending"}""")
            wire.update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"B","status":"in_progress","title":"Second command running"}""")
            runCurrent()
            assertEquals(listOf("A", "B"), pendingIds())

            wire.update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"B","status":"completed"}""")
            wire.update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"B","status":"in_progress"}""")
            wire.update(prompt.sid, """{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"Continuing after B"}}""")
            wire.update(prompt.sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Done"}}""")
            runCurrent()
            assertEquals(listOf("A"), pendingIds())
            val completed = host.history().filterIsInstance<StableAcpToolCall>().single()
            assertEquals("B", completed.toolCallId)
            assertEquals("completed", completed.status)
            assertTrue(host.history().any { it is StableReasoning })

            wire.complete(prompt, "end_turn")
            assertEquals(RequestFinish.Finish, running.await())
            assertEquals(emptyList(), pendingIds())
            val commits = host.history()
            val orphan = commits.filterIsInstance<StableAcpToolCall>().single { it.toolCallId == "A" }
            assertEquals("failed", orphan.status)
            assertTrue(orphan.summary.orEmpty().contains("end_turn"))
            val final = commits.filterIsInstance<StableAssistantMessage>().single()
            assertEquals(MessagePhase.FinalAnswer, final.phase)
            assertEquals(listOf(ContentItem.OutputText("Done")), final.content)
            assertTrue(commits.indexOf(orphan) < commits.indexOf(final))
            assertTrue(commits.none { it is StableError })
        }
    }

    @Test
    fun cancelledPromptReplyRetiresAnOrphanWithoutMarkingPartialTextFinal() = runTest {
        val host = seededHost("ext-live")
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"A","title":"First command","status":"in_progress"}""")
            update(prompt.sid, """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Partial answer"}}""")
            complete(prompt, "cancelled")
        })
        withProvider(host, { wire }) { provider ->
            val failure = assertFailsWith<IllegalStateException> {
                request(provider, host, host.accept(user("Run command")))
            }
            val commits = host.history()
            val orphan = commits.filterIsInstance<StableAcpToolCall>().single()
            assertEquals("A", orphan.toolCallId)
            assertEquals("failed", orphan.status)
            assertTrue(host.storage.getUnstableAtOrNull(host.storage.latestIndex()).orEmpty().isEmpty())
            assertEquals(MessagePhase.Commentary, commits.filterIsInstance<StableAssistantMessage>().single().phase)
            assertTrue(failure.message.orEmpty().contains("cancelled"))
            assertTrue(commits.none { it is StableError })
        }
    }

    @Test
    fun commandNormalizationPreservesNonZeroExitAndStripsDecodedNul() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"cmd","kind":"execute","status":"in_progress","rawInput":{"CommandLine":"printf test","toolSummary":"Print\ntext\u0000"}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"cmd","status":"completed","rawOutput":{"stdout":"a\u0000b\\u0000","stderr":"permission denied","message":"Spawn failed","error":{"code":"EACCES"},"exit_code":7}}""")
            answer(prompt, "Done")
        })
        withProvider(host, { wire }) { provider ->
            request(provider, host, host.accept(user("Run command")))
            val pending = host.history().filterIsInstance<UnstableSnapshot>().flatMap { it.events }.filterIsInstance<PendingSpawnTerminal>().single()
            val completed = host.history().filterIsInstance<StableSpawnTerminal>().single()
            val args = completed.arguments
            assertEquals(pending.callId, completed.callId)
            assertEquals("printf test", args.cmd)
            assertEquals("Print text", args.name)
            assertEquals(0L, args.timeout)
            assertEquals(false, args.notifyOnExit)
            val result = assertIs<StableSpawnTerminalResult.Output>(completed.result).value
            assertEquals(7, result.exitCode)
            assertEquals("ab\\u0000\npermission denied\nSpawn failed\n{\"code\":\"EACCES\"}", result.output)
        }
    }

    @Test
    fun editUsesStandardDiffOrAgyInputsAndFallsBackForUnknownOverwrite() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"diff","kind":"edit","status":"in_progress","content":[{"type":"diff","path":"/repo/file","oldText":"old\n","newText":"new\n"}]}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"diff","status":"completed","rawOutput":{}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"edit","name":"edit_file","status":"completed","rawInput":{"Path":"/repo/file","Edits":[{"Target":"new","Replacement":"first"},{"Target":"second","Replacement":""}]}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"write","name":"write_file","status":"completed","rawInput":{"Path":"/repo/new","Content":"hello\n","Overwrite":false}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"overwrite","name":"write_file","status":"completed","rawInput":{"Path":"/repo/file","Content":"replacement\n","Overwrite":true}}""")
            answer(prompt, "Done")
        })
        withProvider(host, { wire }) { provider ->
            request(provider, host, host.accept(user("Edit files")))
            val pending = host.history().filterIsInstance<UnstableSnapshot>().flatMap { it.events }.filterIsInstance<PendingPatch>().single()
            val patches = host.history().filterIsInstance<StablePatch>().associateBy { it.callId }
            assertEquals(pending.diff, patches.getValue("diff").diff)
            val standard = assertIs<UpdateFileHunk>(pending.diff.hunks.single()).chunks.single()
            assertEquals(listOf("old"), standard.oldLines)
            assertEquals(listOf("new"), standard.newLines)
            val edits = assertIs<UpdateFileHunk>(patches.getValue("edit").diff.hunks.single()).chunks
            assertEquals(listOf(listOf("first"), emptyList()), edits.map { it.newLines })
            assertEquals("hello\n", assertIs<AddFileHunk>(patches.getValue("write").diff.hunks.single()).contents)
            assertTrue(patches.values.all { it.result is StablePatchToolExecutionResult.Success })
            assertEquals("overwrite", host.history().filterIsInstance<StableAcpToolCall>().single().toolCallId)
        }
    }

    @Test
    fun invalidNativePatchDiagnosticStaysInProjectedSummary() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"bad","kind":"edit","status":"completed","content":[{"type":"diff","path":"/repo/file","oldText":"old\r\n","newText":"new\r\n"}]}""")
            answer(prompt, "Done")
        })
        withProvider(host, { wire }) { provider ->
            request(provider, host, host.accept(user("Edit")))
            val call = host.history().filterIsInstance<StableAcpToolCall>().single()
            assertEquals("bad", call.toolCallId)
            assertTrue("CR or CRLF line endings" in call.summary.orEmpty(), call.summary)
            assertTrue(call.content.orEmpty().isNotEmpty())
        }
    }

    @Test
    fun nativePlanAndUpdateStepsProjectTerminalStatesAndKeepActivePlanInSettings() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"plan","entries":[{"content":"Build","status":"in_progress"},{"content":"Optional","status":"skipped"}]}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"steps","name":"update_steps","status":"in_progress","rawInput":{"steps":[{"title":"Build","status":"failed"},{"title":"Optional","status":"skipped"},{"title":"Verify","status":"pending"}]}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"steps","status":"completed"}""")
            answer(prompt, "Done")
        })
        withProvider(host, { wire }) { provider ->
            request(provider, host, host.accept(user("Make a plan")))
            val pending = host.history().filterIsInstance<UnstableSnapshot>().flatMap { it.events }.filterIsInstance<PendingPlanUpdate>().single()
            val plans = host.history().filterIsInstance<StablePlanUpdate>()
            assertEquals(2, plans.size)
            assertEquals(listOf(StepStatus.InProgress, StepStatus.Completed), plans.first().arguments.plan.map { it.status })
            val tool = plans.last()
            assertEquals("steps", tool.callId)
            assertEquals(pending.arguments, tool.arguments)
            assertEquals(listOf(StepStatus.Completed, StepStatus.Completed, StepStatus.Pending), tool.arguments.plan.map { it.status })
            assertEquals("Build: failed\nOptional: skipped", tool.arguments.explanation)
            assertEquals(tool.arguments, host.settings().plan)
            val planRow = host.storage.getCommitsIn(0..host.storage.latestIndex(), setOf(AgentCommitType.PlanUpdate))
                .single { it.commit == tool }
            val settlement = host.storage.getCommitsIn(planRow.index..planRow.index, AgentCommitType.All).map { it.commit }
            assertTrue(settlement.filterIsInstance<UnstableSnapshot>().single().events.isEmpty())
            assertEquals(tool.arguments, settlement.filterIsInstance<KodexAgentSettings>().single().plan)
        }
    }

    @Test
    fun searchProjectsItsQueryAndFallbackKeepsStandardPayloadsInPendingAndStableRecords() = runTest {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"search","kind":"search","status":"completed","rawInput":{"Query":"Kotlin coroutines"}}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"unknown-search","kind":"search","status":"in_progress","content":[{"type":"terminal","terminalId":"term"},{"type":"content","content":{"type":"text","text":"some\u0000 text"}}],"locations":[{"path":"/a\u0000/b","line":7}]}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"unknown-search","status":"completed","rawOutput":{"nest":[{"a\u0000b":"c\u0000d","bool":true,"number":9,"empty":null}]}}""")
            answer(prompt, "Done")
        })
        withProvider(host, { wire }) { provider ->
            request(provider, host, host.accept(user("Search docs")))
            val search = host.history().filterIsInstance<StableWebSearchCall>().single()
            assertEquals("Kotlin coroutines", assertIs<WebSearchAction.Search>(search.item.action).query)
            val pending = host.history().filterIsInstance<UnstableSnapshot>().flatMap { it.events }.filterIsInstance<PendingAcpToolCall>().single()
            val fallback = host.history().filterIsInstance<StableAcpToolCall>().single()
            assertEquals("unknown-search", fallback.toolCallId)
            assertEquals(pending.content, fallback.content)
            assertEquals(pending.locations, fallback.locations)
            assertEquals("/a/b", fallback.locations?.single()?.jsonObject?.get("path")?.jsonPrimitive?.content)
            assertTrue("some text" in pending.content.toString())
            assertEquals("""{"nest":[{"ab":"cd","bool":true,"number":9,"empty":null}]}""", fallback.rawOutput.toString())
        }
    }

    @Test
    fun nonNormalStopReasonsAreObservedWithoutMakingPartialTextFinal() = runTest {
        for (reason in listOf("max_tokens", "max_turn_requests", "refusal")) {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(onPrompt = { prompt ->
                update(prompt.sid, """{"sessionUpdate":"agent_message_chunk","content":{"text":"Partial answer"}}""")
                complete(prompt, reason)
            })
            withProvider(host, { wire }) { provider ->
                val failure = assertFailsWith<IllegalStateException> {
                    request(provider, host, host.accept(user("Answer")))
                }
                assertTrue(failure.message.orEmpty().contains(reason))
                val partial = host.history().filterIsInstance<StableAssistantMessage>().single()
                assertEquals(MessagePhase.Commentary, partial.phase)
                assertEquals(listOf(ContentItem.OutputText("Partial answer")), partial.content)
            }
        }
    }

    @Test
    fun knownAgyAlertsTerminateWithoutCommittingAnAssistantAnswer() = runTest {
        for (body in listOf(
            "Your AI credits balance is too low to continue.",
            "There was a network issue connecting to the server, please try again.",
            "NOT_FOUND (code 404): Requested entity was not found.",
            "FAILED_PRECONDITION (code 400): User location is not supported for the API use.",
            "Individual quota reached. Resets in 15 minutes.",
            "5-hour third-party usage limit reached. Resets in 2 hours.",
            "failed to construct executor: complete diagnostic",
        )) {
            val notice = "⚠ $body"
            for (chunks in listOf(listOf("\n$notice\n"), listOf(notice), listOf("⚠ ", body))) {
                val host = TestHost(acpSettings())
                val wire = ProviderWire(openConfigOptionsJson = HealthyAgyConfigOptionsJson, onPrompt = { prompt ->
                    for (chunk in chunks) messageChunk(prompt.sid, chunk)
                    complete(prompt, "end_turn")
                })
                withProvider(host, { wire }, command = "agy") { provider ->
                    val error = assertFailsWith<IllegalStateException> {
                        request(provider, host, host.accept(user("Work")))
                    }
                    assertEquals(notice, error.message, "Chunks: $chunks")
                    assertTrue(host.history().none { it is StableAssistantMessage }, notice)
                    if (chunks == listOf("\n$notice\n")) {
                        assertTrue(host.outputs.single().none { it is AgentStreamEvent.TextDelta }, notice)
                    }
                }
            }
        }
    }

    @Test
    fun unknownAgyWireAlertIsInterceptedButStandardAcpKeepsTheSameText() = runTest {
        val frame = "\r\n⚠\uFE0F\tUpstream service temporarily overloaded.\r\n"
        for (command in listOf("agy", "test-acp")) {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(
                openConfigOptionsJson = if (command == "agy") HealthyAgyConfigOptionsJson else null,
                onPrompt = { prompt ->
                    messageChunk(prompt.sid, frame, updateType = "assistant_message")
                    complete(prompt, "end_turn")
                },
            )
            withProvider(host, { wire }, command = command) { provider ->
                val turn = host.accept(user("Work"))
                if (command == "agy") {
                    val error = assertFailsWith<IllegalStateException> { request(provider, host, turn) }
                    assertEquals(frame.trim(), error.message)
                    assertTrue(host.history().none { it is StableAssistantMessage })
                    assertTrue(host.outputs.single().none { it is AgentStreamEvent.TextDelta })
                } else {
                    assertEquals(RequestFinish.Finish, request(provider, host, turn))
                    assertEquals(assistant(frame), host.history().filterIsInstance<StableAssistantMessage>().single())
                    assertEquals(listOf(frame), host.textDeltas())
                }
            }
        }
    }

    @Test
    fun agyAlertBeforeToolSettlementRetainsTheDiagnosticWithoutCommentary() = runTest {
        for (body in listOf(
            "NOT_FOUND (code 404): Requested entity was not found.", // #2302 c98
            "There was a network issue connecting to the server, please try again.", // #2014 c567
        )) {
            val frame = "\n⚠ $body\n"
            for (chunks in listOf(listOf(frame), listOf("\n⚠ ", "$body\n"))) {
                val host = TestHost(acpSettings())
                val wire = ProviderWire(openConfigOptionsJson = HealthyAgyConfigOptionsJson, onPrompt = { prompt ->
                    update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"lookup","title":"Lookup","status":"in_progress"}""")
                    for (chunk in chunks) messageChunk(prompt.sid, chunk)
                    update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"lookup","status":"completed"}""")
                    complete(prompt, "end_turn")
                })
                withProvider(host, { wire }, command = "agy") { provider ->
                    val error = assertFailsWith<IllegalStateException> {
                        request(provider, host, host.accept(user("Work")))
                    }
                    assertEquals(frame.trim(), error.message, "Chunks: $chunks")
                    val history = host.history()
                    assertEquals("completed", history.filterIsInstance<StableAcpToolCall>().single().status)
                    assertTrue(history.none { it is StableAssistantMessage })
                    assertEquals(if (chunks.size == 1) 0 else 1, host.outputs.single().count { it == AgentStreamEvent.PartEnded })
                }
            }
        }
    }

    @Test
    fun trailingAgyAlertKeepsEarlierTextAsCommentaryAndRetainsUsage() = runTest {
        val host = TestHost(acpSettings())
        val answer = "Working on it..."
        val frame = "\n⚠ Your AI credits balance is too low to continue.\n"
        val wire = ProviderWire(openConfigOptionsJson = HealthyAgyConfigOptionsJson, onPrompt = { prompt ->
            messageChunk(prompt.sid, answer)
            messageChunk(prompt.sid, frame)
            update(prompt.sid, """{"sessionUpdate":"usage_update","used":120,"size":240}""")
            complete(prompt, "end_turn")
        })
        withProvider(host, { wire }, command = "agy") { provider ->
            val error = assertFailsWith<IllegalStateException> {
                request(provider, host, host.accept(user("Work")))
            }
            assertEquals(frame.trim(), error.message)
            val history = host.history()
            assertEquals(assistant(answer).copy(phase = MessagePhase.Commentary), history.filterIsInstance<StableAssistantMessage>().single())
            assertEquals(LlmRequestMeta.Usage(120, 240), history.filterIsInstance<LlmRequestMeta.Usage>().single())
            assertEquals(listOf(answer), host.textDeltas())
        }
    }

    @Test
    fun agyWarningLinesFoldBackIntoOrdinaryAnswersInOrder() = runTest {
        for (chunks in listOf(
            listOf("风险提示：", "\n⚠ 注意：此处有风险\n", "建议如下..."),
            listOf("\n⚠ 注意：\n", "详细说明..."),
            listOf("⚠ failed to construct executor: 根因如下\n\n1. ..."),
        )) {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(openConfigOptionsJson = HealthyAgyConfigOptionsJson, onPrompt = { prompt ->
                for (chunk in chunks) messageChunk(prompt.sid, chunk)
                complete(prompt, "end_turn")
            })
            withProvider(host, { wire }, command = "agy") { provider ->
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Explain this warning"))))
                assertEquals(assistant(chunks.joinToString("")), host.history().filterIsInstance<StableAssistantMessage>().single())
                assertEquals(chunks, host.textDeltas())
                assertIs<AgentStreamEvent.MessageStarted>(host.outputs.single().first())
            }
        }
    }

    @Test
    fun agyAlertBeforeToolDoesNotOverrideARecoveredFinalAnswer() = runTest {
        val host = TestHost(acpSettings())
        val finalText = "Recovered and finished."
        val wire = ProviderWire(openConfigOptionsJson = HealthyAgyConfigOptionsJson, onPrompt = { prompt ->
            messageChunk(prompt.sid, "\n⚠ There was a network issue connecting to the server, please try again.\n")
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"lookup","title":"Retry lookup","status":"completed"}""")
            answer(prompt, finalText)
        })
        withProvider(host, { wire }, command = "agy") { provider ->
            assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Work"))))
            assertEquals(assistant(finalText), host.history().filterIsInstance<StableAssistantMessage>().single())
            assertEquals(listOf(finalText), host.textDeltas())
        }
    }

    @Test
    fun agyAlertDoesNotTurnCooperativePreemptionIntoAFailure() = runTest {
        val notice = "⚠ Your AI credits balance is too low to continue."
        for (chunks in listOf(listOf("\n$notice\n"), listOf("⚠ ", "Your AI credits balance is too low to continue."))) {
            val host = seededHost("ext-live")
            val wire = ProviderWire(openConfigOptionsJson = HealthyAgyConfigOptionsJson)
            withProvider(host, { wire }, command = "agy") { provider ->
                val running = async { request(provider, host, host.accept(user("Work"))) }
                val prompt = wire.prompts.receive()
                for (chunk in chunks) wire.messageChunk(prompt.sid, chunk)
                host.leading = user("Follow up")
                host.signalSteer()
                runCurrent()
                assertEquals(listOf(prompt.sid), wire.cancellations)
                wire.complete(prompt, "cancelled")
                assertEquals(RequestFinish.Continue, running.await())
                assertTrue(host.history().none { it is StableAssistantMessage || it is StableError })
            }
        }
    }

    @Test
    fun agyReasoningBoundaryKeepsAlertOnlyWhenThereIsNoPrecedingText() = runTest {
        val frame = "\n⚠ 注意：此处有风险\n"
        for (prefix in listOf("", "Working...")) {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(openConfigOptionsJson = HealthyAgyConfigOptionsJson, onPrompt = { prompt ->
                if (prefix.isNotEmpty()) messageChunk(prompt.sid, prefix)
                messageChunk(prompt.sid, frame)
                messageChunk(prompt.sid, "Thinking", updateType = "agent_thought_chunk")
                complete(prompt, "end_turn")
            })
            withProvider(host, { wire }, command = "agy") { provider ->
                if (prefix.isEmpty()) {
                    val error = assertFailsWith<IllegalStateException> {
                        request(provider, host, host.accept(user("Work")))
                    }
                    val history = host.history()
                    assertEquals(1, history.count { it is StableReasoning })
                    assertEquals(frame.trim(), error.message)
                    assertTrue(history.filterIsInstance<StableAssistantMessage>().isEmpty())
                    assertTrue(host.textDeltas().isEmpty())
                } else {
                    assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Work"))))
                    val history = host.history()
                    assertEquals(1, history.count { it is StableReasoning })
                    assertEquals(
                        listOf(
                            assistant(prefix + frame).copy(phase = MessagePhase.Commentary),
                            StableAssistantMessage(content = emptyList(), phase = MessagePhase.FinalAnswer),
                        ),
                        history.filterIsInstance<StableAssistantMessage>(),
                    )
                    assertEquals(listOf(prefix, frame), host.textDeltas())
                }
            }
        }
    }

    @Test
    fun agyAlertIsNotCommittedByRpcFailureCleanup() = runTest {
        val notice = "⚠ There was a network issue connecting to the server, please try again."
        for (chunks in listOf(listOf("\n$notice\n"), listOf("⚠ ", "There was a network issue connecting to the server, please try again."))) {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(openConfigOptionsJson = HealthyAgyConfigOptionsJson, onPrompt = { prompt ->
                for (chunk in chunks) messageChunk(prompt.sid, chunk)
                fail(prompt.id, "Prompt request failed")
            })
            withProvider(host, { wire }, command = "agy") { provider ->
                val failure = assertFailsWith<AcpRpcException> {
                    request(provider, host, host.accept(user("Work")))
                }
                assertTrue(failure.message.orEmpty().contains("Prompt request failed"))
                assertTrue(host.history().none { it is StableAssistantMessage })
            }
        }
    }

    private fun TestHost.textDeltas(): List<String> = outputs.single().filterIsInstance<AgentStreamEvent.TextDelta>().map { it.delta }

    @Test
    fun steerFormattingPreservesUserMedia() {
        val input = StableUserMessage(
            listOf(ContentItem.InputText("Inspect this"), ContentItem.InputImage("data:image/png;base64,iVBORw0KGgo=")),
        )
        assertEquals(
            listOf(AcpPromptPart.Text("Inspect this"), AcpPromptPart.Image("image/png", "iVBORw0KGgo=")),
            formatSteerAsPromptParts(listOf(input)),
        )
    }
}

val acpSilentEndTurnTest by testSuite {
    val completedToolUpdates = mapOf(
        AgentCommitType.ToolSpawnTerminal to
            """{"sessionUpdate":"tool_call","toolCallId":"cmd","name":"run_command","status":"completed","rawInput":{"CommandLine":"pwd"},"rawOutput":{"stdout":"/repo","exit_code":0}}""",
        AgentCommitType.ToolPatch to
            """{"sessionUpdate":"tool_call","toolCallId":"edit","name":"edit_file","status":"completed","rawInput":{"Path":"/repo/file","Edits":[{"Target":"old","Replacement":"new"}]}}""",
        AgentCommitType.AcpToolCall to
            """{"sessionUpdate":"tool_call","toolCallId":"lookup","title":"Lookup","status":"completed"}""",
    )
    for ((toolType, updateJson) in completedToolUpdates) {
        test("$toolType and thoughts followed by a newline seal the turn without blank commentary") {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(openConfigOptionsJson = HealthyAgyConfigOptionsJson, onPrompt = { prompt ->
                update(prompt.sid, updateJson)
                messageChunk(prompt.sid, "Reviewing the result", updateType = "agent_thought_chunk")
                messageChunk(prompt.sid, "\n")
                complete(prompt, "end_turn")
            })
            testScope.withProvider(host, { wire }, command = "agy") { provider ->
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Work"))))
                val history = host.history()
                assertEquals(1, history.count { it.commitType == toolType })
                assertEquals(listOf(silentFinal), history.filterIsInstance<StableAssistantMessage>())
                assertEquals(1, history.count { it is StableReasoning })
                assertTrue(history.none { it is StableError })
                val stream = host.outputs.single()
                assertEquals(listOf("\n"), stream.filterIsInstance<AgentStreamEvent.TextDelta>().map { it.delta })
                assertEquals(2, stream.count { it == AgentStreamEvent.PartEnded })
                assertEquals(AgentStreamEvent.PartEnded, stream.last())
                host.assertAssistantFinal()
            }
        }
    }

    test("a settled pending tool and trailing thoughts seal in the same batch as continuation and usage") {
        val host = TestHost(acpSettings())
        val wire = ProviderWire(openConfigOptionsJson = HealthyAgyConfigOptionsJson, onPrompt = { prompt ->
            update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"lookup","title":"Lookup","status":"in_progress"}""")
            update(prompt.sid, """{"sessionUpdate":"tool_call_update","toolCallId":"lookup","status":"completed"}""")
            messageChunk(prompt.sid, "Reviewing the result", updateType = "agent_thought_chunk")
            update(prompt.sid, """{"sessionUpdate":"usage_update","used":12,"size":42}""")
            complete(prompt, "end_turn")
        })
        testScope.withProvider(host, { wire }, command = "agy") { provider ->
            assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Work"))))
            val history = host.history()
            assertEquals("completed", history.filterIsInstance<StableAcpToolCall>().single().status)
            assertEquals(listOf(silentFinal), history.filterIsInstance<StableAssistantMessage>())
            val frontier = host.currentFrontier()
            val closingBatch = host.storage.getCommitsIn(
                frontier.mainTrackIndex..frontier.mainTrackIndex, AgentCommitType.All, frontier.revertClock,
            ).map { it.commit }
            assertEquals(
                listOf(ReasoningItemReasoningSummary.SummaryText("Reviewing the result")),
                assertIs<StableReasoning>(closingBatch[0]).item.summary,
            )
            assertEquals(silentFinal, closingBatch[1])
            assertEquals(LlmRequestMeta.Usage(12, 42), closingBatch[2])
            assertIs<StableContinuation>(closingBatch[3])
            assertEquals(1, host.outputs.single().count { it == AgentStreamEvent.PartEnded })
            host.assertAssistantFinal()
        }
    }

    for (planProgress in listOf(false, true)) {
        test("committed ${if (planProgress) "plan" else "nonblank commentary"} permits a silent end_turn") {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(onPrompt = { prompt ->
                if (planProgress) {
                    update(prompt.sid, """{"sessionUpdate":"plan","entries":[{"content":"Build","status":"in_progress"}]}""")
                } else {
                    messageChunk(prompt.sid, "Starting work")
                    messageChunk(prompt.sid, "Thinking", updateType = "agent_thought_chunk")
                }
                messageChunk(prompt.sid, "\n")
                complete(prompt, "end_turn")
            })
            testScope.withProvider(host, { wire }) { provider ->
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Work"))))
                val history = host.history()
                val messages = if (planProgress) {
                    assertEquals("Build", history.filterIsInstance<StablePlanUpdate>().single().arguments.plan.single().step)
                    listOf(silentFinal)
                } else {
                    listOf(assistant("Starting work").copy(phase = MessagePhase.Commentary), silentFinal)
                }
                assertEquals(messages, history.filterIsInstance<StableAssistantMessage>())
                host.assertAssistantFinal()
            }
        }
    }

    for (scenario in listOf("no output", "only whitespace", "only orphan tool")) {
        test("$scenario cannot justify a silent end_turn") {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(onPrompt = { prompt ->
                if (scenario == "only orphan tool") {
                    update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"orphan","title":"Lookup","status":"pending"}""")
                }
                if (scenario != "no output") messageChunk(prompt.sid, "\n")
                complete(prompt, "end_turn")
            })
            testScope.withProvider(host, { wire }) { provider ->
                val failure = assertFailsWith<IllegalStateException> {
                    request(provider, host, host.accept(user("Work")))
                }
                assertEquals("ACP turn stopped with reason: end_turn (no final message).", failure.message)
                val history = host.history()
                assertTrue(history.none { it is StableAssistantMessage })
                assertEquals(if (scenario == "no output") 0 else 1, host.outputs.single().count { it == AgentStreamEvent.PartEnded })
                if (scenario == "only orphan tool") {
                    val orphan = history.filterIsInstance<StableAcpToolCall>().single()
                    assertEquals("failed", orphan.status)
                    assertTrue(orphan.summary.orEmpty().contains("end_turn"))
                    assertTrue(host.storage.getUnstableAtOrNull(host.storage.latestIndex()).orEmpty().isEmpty())
                }
            }
        }
    }

    for (beforeBoundary in listOf(false, true)) {
        test("agy alert ${if (beforeBoundary) "before a boundary" else "in the current message"} overrides completed tool progress") {
            val host = TestHost(acpSettings())
            val frame = "\n⚠ Individual quota reached. Resets in 15 minutes.\n"
            val wire = ProviderWire(openConfigOptionsJson = HealthyAgyConfigOptionsJson, onPrompt = { prompt ->
                update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"lookup","title":"Lookup","status":"completed"}""")
                messageChunk(prompt.sid, frame)
                if (beforeBoundary) {
                    messageChunk(prompt.sid, "Thinking", updateType = "agent_thought_chunk")
                    messageChunk(prompt.sid, "\n")
                }
                complete(prompt, "end_turn")
            })
            testScope.withProvider(host, { wire }, command = "agy") { provider ->
                val failure = assertFailsWith<IllegalStateException> {
                    request(provider, host, host.accept(user("Work")))
                }
                assertEquals(frame.trim(), failure.message)
                val history = host.history()
                assertEquals("completed", history.filterIsInstance<StableAcpToolCall>().single().status)
                assertTrue(history.none { it is StableAssistantMessage })
            }
        }
    }

    for (withProgress in listOf(false, true)) {
        test("native ask with a blank tail stays pending ${if (withProgress) "after tool progress" else "without other progress"}") {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(onPrompt = { prompt ->
                if (withProgress) {
                    update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"lookup","title":"Lookup","status":"completed"}""")
                }
                update(prompt.sid, """{"sessionUpdate":"tool_call","toolCallId":"ask","name":"ask_question","status":"pending","args":{"questions":[{"id":"q1","question":"Ship now?"}]}}""")
                messageChunk(prompt.sid, "\n")
                complete(prompt, "end_turn")
            })
            testScope.withProvider(host, { wire }) { provider ->
                assertEquals(RequestFinish.Finish, request(provider, host, host.accept(user("Work"))))
                val ask = host.storage.getAskUsersAt(host.storage.latestIndex()).single()
                assertEquals("q1", ask.questions.questions.single().id)
                assertEquals(AskUserDeliveryMode.SteerTurn, ask.deliveryMode)
                assertTrue(ask.isPending)
                val history = host.history()
                val calls = history.filterIsInstance<StableAcpToolCall>().map { it.toolCallId }
                assertEquals(if (withProgress) listOf("lookup") else emptyList(), calls)
                assertTrue(history.none { it is StableAssistantMessage || it is StableError })
                assertEquals(AgentStreamEvent.PartEnded, host.outputs.single().last())
            }
        }
    }
}

private val silentFinal = StableAssistantMessage(emptyList(), phase = MessagePhase.FinalAnswer)

private suspend fun TestHost.assertAssistantFinal() {
    val frontier = currentFrontier()
    assertEquals(AgentState.Completed.Success, storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex))
}

private suspend fun ProviderWire.messageChunk(sessionId: String, text: String, updateType: String = "agent_message_chunk") {
    update(sessionId, buildJsonObject {
        put("sessionUpdate", updateType)
        put("content", buildJsonObject {
            put("type", "text")
            put("text", text)
        })
    }.toString())
}
