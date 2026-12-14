@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.impl.AgentContextPrefixResolver
import io.github.stream29.kodex.agentcontext.prefix.subagentHierarchyInstructions
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.contract.AskUserDisabledException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.openai.RequestUserInputMode
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AcpUnifiedContextInjectionTest {
    @Test
    fun acpSamplingAndCompactPassIncludeWorkspaceDocsFalseWithZeroRemoteScanAndProjectPathAndShells() = runTest {
        var remoteScanCalls = 0
        val includeDocsFlags = mutableListOf<Boolean>()
        val resolver = AgentContextPrefixResolver(
            contextSettings = MutableStateFlow(TestAcpContextSettings()),
            remoteContextProvider = { _, _, _ ->
                remoteScanCalls++
                error("ACP must never trigger remoteContextProvider")
            },
            agentPathProvider = { listOf(2, 9) },
            availableShellsProvider = { envId ->
                assertEquals("env-1", envId)
                listOf("bash", "python")
            },
        )
        val prefixSource = AgentContextPrefixSource { settings, includeWorkspaceDocs ->
            includeDocsFlags += includeWorkspaceDocs
            resolver.resolve(settings, AgentId(1), includeWorkspaceDocs)
        }

        val host = TestHost(acpSettings())
        val wire = ProviderWire(
            createdSessionId = "ext-zero-scan",
            supportsAppend = true,
            advertiseCompact = true,
        )
        withProvider(host, { wire }, injectKodexSystemPrompt = true) { provider ->
            val turn = async { request(provider, host, host.accept(user("hello")), prefixSource) }
            val prompt = wire.prompts.receive()
            val expectedDelta = renderAcpRuntimeStateDelta(
                AgentContextPrefix(
                    cwd = "/repo",
                    requestUserInputMode = RequestUserInputMode.AskUser,
                    agentPath = listOf(2, 9),
                    availableShells = listOf("bash", "python"),
                ),
            )
            assertEquals(listOf(expectedDelta, "hello"), prompt.texts)
            val appended = wire.newSessionParams.single()
                .getValue("systemPrompt").jsonObject
                .getValue("content").jsonArray.single().jsonObject
                .getValue("text").jsonPrimitive.content
            assertContains(appended, subagentHierarchyInstructions(listOf(2, 9)))
            wire.answer(prompt, "done")
            assertEquals(RequestFinish.Finish, turn.await())

            val compactJob = async { compact(provider, host, prefixSource) }
            val compactPrompt = wire.prompts.receive()
            assertEquals(listOf("/compact"), compactPrompt.texts)
            wire.answer(compactPrompt, "Compacted summary")
            compactJob.await()
        }

        assertEquals(0, remoteScanCalls)
        assertEquals(listOf(false, false), includeDocsFlags)
    }

    @Test
    fun standardAndAntigravityAppendDeliverStaticCoreViaAppendAndDeltaOnlyOnFirstChangeResumeOrStaticCoreChange() = runTest {
        for (antigravity in listOf(false, true)) {
            val host = TestHost(acpSettings())
            var shells = listOf("bash")
            var path = listOf(1)
            val prefixSource = testAcpPrefixSource(agentPath = listOf(1), availableShells = { shells })
            val dynamicPathSource = AgentContextPrefixSource { settings, includeWorkspaceDocs ->
                assertFalse(includeWorkspaceDocs)
                AgentContextPrefix(
                    cwd = settings.cwd.path,
                    requestUserInputMode = settings.requestUserInputMode,
                    agentPath = path,
                    availableShells = shells,
                )
            }
            val w1 = ProviderWire(
                createdSessionId = "ext-append",
                supportsAppend = !antigravity,
                supportsAntigravityAppend = antigravity,
            )
            val w2 = ProviderWire(
                createdSessionId = "ext-append",
                supportsAppend = !antigravity,
                supportsAntigravityAppend = antigravity,
            )
            val w3 = ProviderWire(
                createdSessionId = "ext-append",
                supportsAppend = !antigravity,
                supportsAntigravityAppend = antigravity,
            )
            val wires = ArrayDeque(listOf(w1, w2, w3))
            var generation = 1L

            fun extractAppend(params: kotlinx.serialization.json.JsonObject): String =
                if (antigravity) {
                    params.getValue("_meta").jsonObject
                        .getValue("antigravity").jsonObject
                        .getValue("systemPrompt").jsonObject
                        .getValue("append").jsonPrimitive.content
                } else {
                    params.getValue("systemPrompt").jsonObject
                        .getValue("content").jsonArray.single().jsonObject
                        .getValue("text").jsonPrimitive.content
                }

            withProvider(
                host,
                wires::removeFirst,
                generation = { generation },
                injectKodexSystemPrompt = true,
            ) { provider ->
                // Turn 1 (Created): static core in append, only runtime delta + business text in prompt.
                val t1 = async { request(provider, host, host.accept(user("turn 1")), prefixSource) }
                val p1 = w1.prompts.receive()
                val expectedStatic1 = renderAcpSystemPromptAppend(listOf(1))
                assertEquals(expectedStatic1, extractAppend(w1.newSessionParams.single()))
                val deltaAskBash = renderAcpRuntimeStateDelta(
                    AgentContextPrefix("/repo", requestUserInputMode = RequestUserInputMode.AskUser, agentPath = listOf(1), availableShells = listOf("bash")),
                )
                assertEquals(listOf(deltaAskBash, "turn 1"), p1.texts)
                w1.answer(p1, "r1")
                assertEquals(RequestFinish.Finish, t1.await())

                // Turn 2 (Reused, unchanged): no reconnect, no delta resend.
                val t2 = async { request(provider, host, host.accept(user("turn 2")), prefixSource) }
                val p2 = w1.prompts.receive()
                assertEquals(listOf("turn 2"), p2.texts)
                assertEquals(listOf("initialize", "session/new", "session/prompt", "session/prompt"), w1.methods)
                w1.answer(p2, "r2")
                assertEquals(RequestFinish.Finish, t2.await())

                // Turn 3 (Reused, AskUser -> NoQuestion and shells cleared): no reconnect, sends revocation delta.
                shells = emptyList()
                host.storage.commit(listOf(host.settings().copy(requestUserInputMode = RequestUserInputMode.NoQuestion)))
                val t3 = async { request(provider, host, host.accept(user("turn 3")), dynamicPathSource) }
                val p3 = w1.prompts.receive()
                val deltaNoQuestionNone = renderAcpRuntimeStateDelta(
                    AgentContextPrefix("/repo", requestUserInputMode = RequestUserInputMode.NoQuestion, agentPath = listOf(1), availableShells = emptyList()),
                )
                assertContains(deltaNoQuestionNone, "<shells>(none)</shells>")
                assertContains(deltaNoQuestionNone, "NoQuestion")
                assertFalse("kodex ask" in deltaNoQuestionNone)
                assertEquals(listOf(deltaNoQuestionNone, "turn 3"), p3.texts)
                assertTrue(w1.isOpen)
                w1.answer(p3, "r3")
                assertEquals(RequestFinish.Finish, t3.await())

                // Turn 4 (Reused, unchanged NoQuestion + empty shells): no resend.
                val t4 = async { request(provider, host, host.accept(user("turn 4")), dynamicPathSource) }
                val p4 = w1.prompts.receive()
                assertEquals(listOf("turn 4"), p4.texts)
                w1.answer(p4, "r4")
                assertEquals(RequestFinish.Finish, t4.await())

                // Turn 5 (Disconnect & reconnect -> Resumed): static core via session/resume append, delta re-delivered.
                onEnvironmentDisconnected("env-1", generation)
                generation++
                val t5 = async { request(provider, host, host.accept(user("turn 5")), dynamicPathSource) }
                val p5 = w2.prompts.receive()
                val resumeRpc = w2.recordedRpcs.single { it.method == "session/resume" }
                assertEquals(expectedStatic1, extractAppend(resumeRpc.params))
                assertEquals(listOf(deltaNoQuestionNone, "turn 5"), p5.texts)
                w2.answer(p5, "r5")
                assertEquals(RequestFinish.Finish, t5.await())

                // Turn 6 (Static core changes via agentPath change): closes w2, re-resumes on w3 with new static core, clears lastDeliveredRuntimeState.
                path = listOf(7, 1)
                val t6 = async { request(provider, host, host.accept(user("turn 6")), dynamicPathSource) }
                val p6 = w3.prompts.receive()
                assertFalse(w2.isOpen)
                val resumeRpc3 = w3.recordedRpcs.single { it.method == "session/resume" }
                assertEquals(renderAcpSystemPromptAppend(listOf(7, 1)), extractAppend(resumeRpc3.params))
                assertEquals(listOf(deltaNoQuestionNone, "turn 6"), p6.texts)
                w3.answer(p6, "r6")
                assertEquals(RequestFinish.Finish, t6.await())
            }
        }
    }

    @Test
    fun unsupportedAndInvalidParamsFallbackInjectOnCreatedWithOrWithoutHistoryAndResumed() = runTest {
        val staticCore = renderAcpSystemPromptAppend(listOf(1))
        val delta = renderAcpRuntimeStateDelta(
            AgentContextPrefix("/repo", requestUserInputMode = RequestUserInputMode.AskUser, agentPath = listOf(1), availableShells = listOf("zsh")),
        )
        val prefixSource = testAcpPrefixSource(availableShells = { listOf("zsh") })

        for (invalidParamsReject in listOf(false, true)) {
            fun makeWire(createdId: String = "ext-fb", resumeMissing: Boolean = false): ProviderWire = ProviderWire(
                createdSessionId = createdId,
                supportsAppend = invalidParamsReject,
                resumeMissing = resumeMissing,
                onOpenSession = { method, id, _, params ->
                    if (invalidParamsReject && method in setOf("session/new", "session/resume") && "systemPrompt" in params) {
                        fail(id, "Invalid params: systemPrompt unsupported", code = -32602)
                        true
                    } else {
                        false
                    }
                },
            )

            // Case A: Created without history -> reused (no duplicate) -> disconnect & Resumed (re-injected) -> reused (no duplicate).
            run {
                val host = TestHost(acpSettings())
                val w1 = makeWire("ext-fb-a")
                val w2 = makeWire("ext-fb-a")
                val wires = ArrayDeque(listOf(w1, w2))
                var generation = 1L
                withProvider(host, wires::removeFirst, generation = { generation }, injectKodexSystemPrompt = true) { provider ->
                    val t1 = async { request(provider, host, host.accept(user("first")), prefixSource) }
                    val p1 = w1.prompts.receive()
                    assertEquals(listOf(staticCore, delta, "first"), p1.texts)
                    w1.answer(p1, "a1")
                    assertEquals(RequestFinish.Finish, t1.await())

                    val t2 = async { request(provider, host, host.accept(user("second")), prefixSource) }
                    val p2 = w1.prompts.receive()
                    assertEquals(listOf("second"), p2.texts)
                    w1.answer(p2, "a2")
                    assertEquals(RequestFinish.Finish, t2.await())

                    onEnvironmentDisconnected("env-1", generation)
                    generation++
                    val t3 = async { request(provider, host, host.accept(user("after reconnect")), prefixSource) }
                    val p3 = w2.prompts.receive()
                    assertEquals(listOf(staticCore, delta, "after reconnect"), p3.texts)
                    w2.answer(p3, "a3")
                    assertEquals(RequestFinish.Finish, t3.await())

                    val t4 = async { request(provider, host, host.accept(user("reused again")), prefixSource) }
                    val p4 = w2.prompts.receive()
                    assertEquals(listOf("reused again"), p4.texts)
                    w2.answer(p4, "a4")
                    assertEquals(RequestFinish.Finish, t4.await())
                }
            }

            // Case B: Created WITH prior history (cold rebuild after resumeMissing).
            run {
                val host = TestHost(acpSettings())
                host.accept(user("prior task"))
                host.storage.commit(listOf(assistant("prior reply")))
                host.seedContinuation("ext-gone", lastDispatchedCommitIndex = 2)
                val wMissing = makeWire(resumeMissing = true)
                val wRebuilt = makeWire("ext-fb-rebuilt")
                val wires = ArrayDeque(listOf(wMissing, wRebuilt))
                withProvider(host, wires::removeFirst, injectKodexSystemPrompt = true) { provider ->
                    val t1 = async { request(provider, host, host.accept(user("continue")), prefixSource) }
                    val p1 = wRebuilt.prompts.receive()
                    val historyInstruction = renderAcpHistoryReadInstruction(AgentId(1), 3, RevertClock(1L))
                    assertEquals(listOf(staticCore, historyInstruction, delta, "continue"), p1.texts)
                    wRebuilt.answer(p1, "rebuilt ok")
                    assertEquals(RequestFinish.Finish, t1.await())

                    val t2 = async { request(provider, host, host.accept(user("follow up")), prefixSource) }
                    val p2 = wRebuilt.prompts.receive()
                    assertEquals(listOf("follow up"), p2.texts)
                    wRebuilt.answer(p2, "done")
                    assertEquals(RequestFinish.Finish, t2.await())
                }
            }
        }
    }

    @Test
    fun compactBeforeFirstPromptPreservesPendingFallbackAndCompactAfterConsumptionRearmsFallback() = runTest {
        val staticCore = renderAcpSystemPromptAppend(listOf(1))
        val delta = renderAcpRuntimeStateDelta(
            AgentContextPrefix("/repo", requestUserInputMode = RequestUserInputMode.AskUser, agentPath = listOf(1), availableShells = listOf("bash")),
        )
        val prefixSource = testAcpPrefixSource(availableShells = { listOf("bash") })

        // Case A: Attach -> /compact BEFORE first normal prompt -> /compact is unpolluted and first normal prompt still delivers full fallback + delta.
        run {
            val host = TestHost(acpSettings())
            host.accept(user("prior"))
            host.storage.commit(listOf(assistant("done")))
            host.seedContinuation("ext-early-compact", lastDispatchedCommitIndex = 2)
            val wire = ProviderWire(createdSessionId = "ext-early-compact", supportsAppend = false, advertiseCompact = true)
            withProvider(host, { wire }, injectKodexSystemPrompt = true) { provider ->
                val compactJob = async { compact(provider, host, prefixSource) }
                val compactPrompt = wire.prompts.receive()
                assertEquals(listOf("/compact"), compactPrompt.texts)
                wire.answer(compactPrompt, "Early summary")
                compactJob.await()

                val t1 = async { request(provider, host, host.accept(user("after early compact")), prefixSource) }
                val p1 = wire.prompts.receive()
                assertEquals(listOf(staticCore, delta, "after early compact"), p1.texts)
                wire.answer(p1, "ok")
                assertEquals(RequestFinish.Finish, t1.await())
            }
        }

        // Case B: Turn 1 consumes pendingFallbackParts -> Turn 2 sends only business text -> native /compact succeeds ->
        // FallbackRequired re-arms pendingFallbackParts AND resets lastDeliveredRuntimeState -> Turn 3 re-delivers static core + delta!
        run {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(createdSessionId = "ext-rearm", supportsAppend = false, advertiseCompact = true)
            withProvider(host, { wire }, injectKodexSystemPrompt = true) { provider ->
                val t1 = async { request(provider, host, host.accept(user("turn 1")), prefixSource) }
                val p1 = wire.prompts.receive()
                assertEquals(listOf(staticCore, delta, "turn 1"), p1.texts)
                wire.answer(p1, "r1")
                assertEquals(RequestFinish.Finish, t1.await())

                val t2 = async { request(provider, host, host.accept(user("turn 2")), prefixSource) }
                val p2 = wire.prompts.receive()
                assertEquals(listOf("turn 2"), p2.texts)
                wire.answer(p2, "r2")
                assertEquals(RequestFinish.Finish, t2.await())

                val compactJob = async { compact(provider, host, prefixSource) }
                val compactPrompt = wire.prompts.receive()
                assertEquals(listOf("/compact"), compactPrompt.texts)
                wire.answer(compactPrompt, "Mid-session summary")
                compactJob.await()

                val t3 = async { request(provider, host, host.accept(user("turn 3 after compact")), prefixSource) }
                val p3 = wire.prompts.receive()
                assertEquals(listOf(staticCore, delta, "turn 3 after compact"), p3.texts)
                wire.answer(p3, "r3")
                assertEquals(RequestFinish.Finish, t3.await())
            }
        }

        // Case C: Applied peer after native /compact resets lastDeliveredRuntimeState ONLY (does not inject static fallback).
        run {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(createdSessionId = "ext-applied-compact", supportsAppend = true, advertiseCompact = true)
            withProvider(host, { wire }, injectKodexSystemPrompt = true) { provider ->
                val t1 = async { request(provider, host, host.accept(user("turn 1")), prefixSource) }
                val p1 = wire.prompts.receive()
                assertEquals(listOf(delta, "turn 1"), p1.texts)
                wire.answer(p1, "r1")
                assertEquals(RequestFinish.Finish, t1.await())

                val compactJob = async { compact(provider, host, prefixSource) }
                val compactPrompt = wire.prompts.receive()
                assertEquals(listOf("/compact"), compactPrompt.texts)
                wire.answer(compactPrompt, "Applied summary")
                compactJob.await()

                val t2 = async { request(provider, host, host.accept(user("turn 2")), prefixSource) }
                val p2 = wire.prompts.receive()
                assertEquals(listOf(delta, "turn 2"), p2.texts)
                wire.answer(p2, "r2")
                assertEquals(RequestFinish.Finish, t2.await())
            }
        }
    }

    @Test
    fun preOnSendEnteredDeferralAndFailureDoNotConsumePendingFallbackOrRuntimeStateDelta() = runTest {
        val staticCore = renderAcpSystemPromptAppend(listOf(1))
        val delta = renderAcpRuntimeStateDelta(
            AgentContextPrefix("/repo", requestUserInputMode = RequestUserInputMode.AskUser, agentPath = listOf(1), availableShells = listOf("bash")),
        )
        val prefixSource = testAcpPrefixSource(availableShells = { listOf("bash") })

        // Case 1: Preempted after watermark write, BEFORE onSendEntered -> returns Deferred without losing fallback or delta.
        run {
            val host = TestHost(acpSettings())
            host.accept(user("prior"))
            host.storage.commit(listOf(assistant("done")))
            host.seedContinuation("ext-defer", lastDispatchedCommitIndex = 2)
            val wire = ProviderWire(createdSessionId = "ext-defer", supportsAppend = false)
            var preemptOnce = true
            host.afterAppend = { _, _ ->
                if (preemptOnce) {
                    preemptOnce = false
                    host.leading = user("preempt-before-send")
                }
            }
            withProvider(host, { wire }, injectKodexSystemPrompt = true) { provider ->
                val turn = host.accept(user("turn 1"))
                assertEquals(RequestFinish.Deferred, request(provider, host, turn, prefixSource))
                assertTrue(wire.isOpen)
                assertTrue(wire.prompts.tryReceive().isFailure)

                host.leading = null
                val retry = async { request(provider, host, host.accept(), prefixSource) }
                val prompt = wire.prompts.receive()
                assertEquals(listOf(staticCore, delta, "turn 1"), prompt.texts)
                wire.answer(prompt, "recovered")
                assertEquals(RequestFinish.Finish, retry.await())
            }
        }

        // Case 2: Failure thrown after watermark write, BEFORE onSendEntered -> rolls back watermark and preserves fallback + delta on retry.
        run {
            val host = TestHost(acpSettings())
            host.accept(user("prior"))
            host.storage.commit(listOf(assistant("done")))
            host.seedContinuation("ext-fail-pre-send", lastDispatchedCommitIndex = 2)
            val wire = ProviderWire(createdSessionId = "ext-fail-pre-send", supportsAppend = false)
            var failOnce = true
            host.afterAppend = { _, _ ->
                if (failOnce) {
                    failOnce = false
                    throw IllegalStateException("pre-send watermark failure")
                }
            }
            withProvider(host, { wire }, injectKodexSystemPrompt = true) { provider ->
                val turn = host.accept(user("turn 1"))
                val failure = assertFailsWith<IllegalStateException> { request(provider, host, turn, prefixSource) }
                assertEquals("pre-send watermark failure", failure.message)
                assertTrue(wire.isOpen)
                assertTrue(wire.prompts.tryReceive().isFailure)

                val retry = async { request(provider, host, host.accept(), prefixSource) }
                val prompt = wire.prompts.receive()
                assertEquals(listOf(staticCore, delta, "turn 1"), prompt.texts)
                wire.answer(prompt, "recovered after failure")
                assertEquals(RequestFinish.Finish, retry.await())
            }
        }
    }

    @Test
    fun disabledSystemPromptSendsStrictNullAppendAndDeliversOnlyHistoryInstructionOnColdStart() = runTest {
        val prefixSource = testAcpPrefixSource(availableShells = { listOf("bash") })

        // Cold start with existing history when injectKodexSystemPrompt = false (Disabled) and peer advertises supportsAppend = true:
        // session/new MUST receive strictly null append (no systemPrompt / _meta), and prompt receives ONLY [historyInstruction, userText].
        run {
            val host = TestHost(acpSettings())
            host.accept(user("historical question"))
            host.storage.commit(listOf(assistant("historical answer")))
            val wire = ProviderWire(createdSessionId = "ext-disabled-cold", supportsAppend = true)
            withProvider(host, { wire }, injectKodexSystemPrompt = false) { provider ->
                val t1 = async { request(provider, host, host.accept(user("continue")), prefixSource) }
                val p1 = wire.prompts.receive()
                val newParams = wire.newSessionParams.single()
                assertNull(newParams["systemPrompt"])
                assertNull(newParams["_meta"])
                val historyInstruction = renderAcpHistoryReadInstruction(AgentId(1), 2, RevertClock(1L))
                assertEquals(listOf(historyInstruction, "continue"), p1.texts)
                wire.answer(p1, "ok")
                assertEquals(RequestFinish.Finish, t1.await())
            }
        }

        // Resumed with injectKodexSystemPrompt = false: session/resume has strictly null append and prompt has zero static core or delta.
        run {
            val host = TestHost(acpSettings())
            host.accept(user("first"))
            host.storage.commit(listOf(assistant("reply")))
            host.seedContinuation("ext-disabled-resume", lastDispatchedCommitIndex = 2)
            val wire = ProviderWire(createdSessionId = "ext-disabled-resume", supportsAppend = true)
            withProvider(host, { wire }, injectKodexSystemPrompt = false) { provider ->
                val t1 = async { request(provider, host, host.accept(user("next")), prefixSource) }
                val p1 = wire.prompts.receive()
                val resumeParams = wire.recordedRpcs.single { it.method == "session/resume" }.params
                assertNull(resumeParams["systemPrompt"])
                assertNull(resumeParams["_meta"])
                assertEquals(listOf("next"), p1.texts)
                wire.answer(p1, "done")
                assertEquals(RequestFinish.Finish, t1.await())
            }
        }
    }

    @Test
    fun noQuestionNativeAskQuestionRejectsAtomicallyRetiresBridgeInvalidatesCursorAndNeverHitsSilentProgressEnd() = runTest {
        val askUpdateJson = """
            {
                "sessionUpdate": "tool_call",
                "toolCallId": "ask-call-1",
                "name": "ask_question",
                "status": "in_progress",
                "rawInput": {
                    "questions": [
                        {"id": "q1", "header": "Confirm", "question": "Proceed?"}
                    ]
                }
            }
        """.trimIndent()

        for (priorProgress in listOf(false, true)) {
            for (peerAlreadySentEndTurn in listOf(false, true)) {
                val host = TestHost(acpSettings().copy(requestUserInputMode = RequestUserInputMode.NoQuestion))
                val wire = ProviderWire(
                    createdSessionId = "ext-noq-$priorProgress-$peerAlreadySentEndTurn",
                    supportsAppend = true,
                    onPrompt = { prompt ->
                        if (priorProgress) {
                            update(
                                prompt.sid,
                                """{"sessionUpdate":"tool_call","toolCallId":"done-cmd","name":"run_command","status":"completed","rawInput":{"CommandLine":"echo ok"},"rawOutput":{"exit_code":0}}""",
                            )
                            update(
                                prompt.sid,
                                """{"sessionUpdate":"tool_call","toolCallId":"pending-cmd","name":"run_command","status":"in_progress","rawInput":{"CommandLine":"sleep 30"}}""",
                            )
                            update(
                                prompt.sid,
                                """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"partial before ask"}}""",
                            )
                        }
                        update(prompt.sid, askUpdateJson)
                        if (peerAlreadySentEndTurn) {
                            complete(prompt, "end_turn")
                        }
                    },
                )
                withProvider(host, { wire }, injectKodexSystemPrompt = true) { provider ->
                    val failure = assertFailsWith<AskUserDisabledException> {
                        request(provider, host, host.accept(user("work autonomously")))
                    }
                    assertEquals(AgentId(1), failure.agentId)
                    val thrown: Throwable = failure
                    assertFalse(thrown is RecoverableTurnInterruptionException)
                    assertFalse(AcpBridgeHandle.isDisconnectError(failure))

                    // Zero AskUserSnapshot written in storage.
                    assertTrue(host.storage.getAskUsersAt(Int.MAX_VALUE).isEmpty())

                    // Bridge unconditionally retired and closed even when peer already sent end_turn.
                    assertFalse(wire.isOpen)
                    assertTrue(wire.closeCount >= 1)

                    // Durable StableContinuationInvalid("native_ask_rejected") written with retainCursor = false (no cursor rewrite after).
                    assertEquals(
                        listOf(StableContinuationInvalid("native_ask_rejected")),
                        host.history().filterIsInstance<StableContinuationInvalid>(),
                    )
                    assertNull(host.externalId(), "Cursor must remain invalidated after flush and pending tool retirement")

                    // Never produced a silent final pseudo-success.
                    assertTrue(
                        host.history().none { it.commitType == AgentCommitType.AssistantMessageFinal },
                        "Must never synthesize silentProgressEnd final assistant message",
                    )

                    if (priorProgress) {
                        // Pending tool retired as failure without restoring cursor.
                        assertEquals(emptyList(), host.storage.getUnstableAtOrNull(host.storage.latestIndex()))
                        val spawns = host.history().filterIsInstance<StableSpawnTerminal>()
                        assertEquals(2, spawns.size)
                        assertIs<StableSpawnTerminalResult.Output>(spawns[0].result)
                        assertIs<StableSpawnTerminalResult.Failure>(spawns[1].result)
                    }
                }
            }
        }

        // Cleanup failures during NoQuestion rejection are attached via addSuppressed and never mask AskUserDisabledException or skip bridge closure.
        run {
            val host = TestHost(acpSettings().copy(requestUserInputMode = RequestUserInputMode.NoQuestion))
            host.beforeSettlePending = { throw IllegalStateException("retire cleanup boom") }
            val wire = ProviderWire(
                createdSessionId = "ext-noq-cleanup-suppressed",
                supportsAppend = true,
                failClose = { IOException("close cleanup boom") },
                onPrompt = { prompt ->
                    update(
                        prompt.sid,
                        """{"sessionUpdate":"tool_call","toolCallId":"pending-cmd","name":"run_command","status":"in_progress","rawInput":{"CommandLine":"sleep 30"}}""",
                    )
                    update(prompt.sid, askUpdateJson)
                    complete(prompt, "end_turn")
                },
            )
            withProvider(host, { wire }, injectKodexSystemPrompt = true) { provider ->
                val failure = assertFailsWith<AskUserDisabledException> {
                    request(provider, host, host.accept(user("work autonomously")))
                }
                assertTrue(
                    failure.suppressedExceptions.any { it.message == "retire cleanup boom" },
                    "Cleanup error must be attached as suppressed: ${failure.suppressedExceptions.toList()}",
                )
                assertFalse(wire.isOpen)
                assertEquals(
                    listOf(StableContinuationInvalid("native_ask_rejected")),
                    host.history().filterIsInstance<StableContinuationInvalid>(),
                )
                assertNull(host.externalId())
            }
        }
    }

    @Test
    fun noQuestionSubagentCompletionRecoveryOmitsUserInputAndKodexAsk() = runTest {
        val host = TestHost(acpSettings().copy(requestUserInputMode = RequestUserInputMode.NoQuestion))
        val wire = ProviderWire(createdSessionId = "ext-noq-subagent", supportsAppend = true)
        withProvider(host, { wire }, injectKodexSystemPrompt = true) { provider ->
            val first = async { request(provider, host, host.accept(user("do task"))) }
            val p1 = wire.prompts.receive()
            wire.answer(p1, "finished reply")
            assertEquals(RequestFinish.Finish, first.await())

            val recovery = async {
                request(provider, host, host.accept().copy(resumeReason = ResumeReason.SubagentCompletionRequired))
            }
            val p2 = wire.prompts.receive()
            val expectedPrompt = renderAcpSubagentCompletionRequiredPrompt(RequestUserInputMode.NoQuestion)
            assertFalse("or user input" in expectedPrompt)
            assertFalse("kodex ask" in expectedPrompt)
            assertEquals(listOf(expectedPrompt), p2.texts)
            wire.answer(p2, "completed")
            assertEquals(RequestFinish.Finish, recovery.await())
        }
    }
}

private data class TestAcpContextSettings(
    override val agentsHome: Path = Path("/backend/agents"),
    override val kodexHome: Path = Path("/backend/kodex"),
    override val codexHome: Path = Path("/backend/codex"),
    override val sources: AgentContextSourceSettings = AgentContextSourceSettings(),
) : AgentContextSettings
