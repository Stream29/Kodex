package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.oshai.kotlinlogging.Level
import io.github.stream29.kodex.agentstate.contract.KodexAgentState as KodexAgentStateContract
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.InvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwdResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdWorkspace
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toResponseHistoryItems
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputBody
import io.github.stream29.kodex.openai.FunctionCallOutputPayload
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiNamespace
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTool
import io.github.stream29.kodex.tool.applypatch.ApplyPatchToolClient
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.plan.PlanTools
import io.github.stream29.kodex.tool.plan.updatePlanTool
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolOutput
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecClient
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecOutput
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecProcessSession
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecToolException
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecTools
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.logging.agent
import io.github.stream29.kodex.utils.logging.global
import io.github.stream29.kodex.utils.logging.session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.schema.json.PropertyBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

val kodexToolRuntimeTest by testSuite {
    testFixture {
        ToolRuntimeTestContext(
            scope = testSuiteCoroutineScope.supervisorChildScope(),
        )
    } closeWith {
        cancelAndJoin()
    } asContextForEach {
        test("pending calls are handled before requesting another response") {
            val extraTool = ReadMediaTestTool()
            val storage = InMemoryKodexAgentStorage(testResponsesSettings())
            var requestCount = 0
            val client = mockOpenAiClient {
                createResponse {
                    requestCount += 1
                    when (requestCount) {
                        1 -> flowOf(
                            ResponsesStreamEvent.OutputItemDone(
                                outputIndex = 0,
                                item = ResponseItem.FunctionCall(
                                    name = ReadMediaTools.Name,
                                    arguments = """{"path":"sample.png"}""",
                                    callId = "call_dynamic",
                                ),
                            ),
                            ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = false)),
                        )

                        2 -> flowOf(
                            ResponsesStreamEvent.OutputItemDone(0, assistantMessage()),
                            ResponsesStreamEvent.Completed(Response(id = "response_2", endTurn = true)),
                        )

                        else -> error("Unexpected request count $requestCount.")
                    }
                }
            }
            val state = KodexAgentState(
                client = client,
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            state.appendUserMessage(listOf(ContentItem.InputText("Use the tool.")))
            state.requestResponseApi()

            RequestOnlyRuntime(state)
                .testToolRuntime(listOf(extraTool))
                .resume()

            assertEquals(2, requestCount)
            val history = storage.stableHistoryItems()
            assertEquals(true, assertIs<ResponseItem.FunctionCallOutput>(history[2]).output.success)
            assertEquals(
                StableReadMedia(
                    callId = "call_dynamic",
                    arguments = ReadMediaToolArguments(path = "sample.png"),
                    result = StableReadMediaResult.Success(
                        ReadMediaToolOutput("data:image/png;base64,done", MediaDetail.High),
                    ),
                ),
                storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.WorkTypes)
                    .map { it.commit }
                    .filterIsInstance<StableReadMedia>()
                    .single(),
            )
            assertEquals(emptyList(), storage.getUnstableAtOrNull(storage.latestIndex()))
        }

        test("ToolRouting rejects ResponsesApiNamespace specs and namespaced calls complete as invalid without invoking plain tool") {
            val namespaceTool = object : Tool {
                override val spec: ToolSpec = ResponsesApiNamespace(
                    name = "shared",
                    description = "namespace",
                    tools = listOf(
                        ResponsesApiTool(
                            name = ReadMediaTools.Name,
                            description = "read_media",
                            parameters = PropertyBuilder().obj { additionalProperties = false },
                        ),
                    ),
                )

                override suspend fun handle(pending: PendingToolCall): AgentCommit.CompletedTool =
                    error("must not run")

                override fun close(): Unit = Unit
            }
            assertFailsWith<IllegalStateException> {
                ToolRouting.index(listOf(namespaceTool))
            }

            var plainCalls = 0
            val plainTool = ReadMediaTestTool {
                plainCalls++
                "done"
            }
            val storage = InMemoryKodexAgentStorage(testResponsesSettings())
            var requestCount = 0
            val state = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse {
                        requestCount++
                        if (requestCount == 1) {
                            flowOf(
                                ResponsesStreamEvent.OutputItemDone(
                                    outputIndex = 0,
                                    item = ResponseItem.FunctionCall(
                                        name = ReadMediaTools.Name,
                                        namespace = "shared",
                                        arguments = """{"path":"a.png"}""",
                                        callId = "call_namespaced",
                                    ),
                                ),
                                ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = false)),
                            )
                        } else {
                            flowOf(
                                ResponsesStreamEvent.OutputItemDone(0, assistantMessage()),
                                ResponsesStreamEvent.Completed(Response(id = "response_2", endTurn = true)),
                            )
                        }
                    }
                },
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            state.appendUserMessage(listOf(ContentItem.InputText("Try namespaced call.")))
            RequestOnlyRuntime(state).testToolRuntime(listOf(plainTool)).resume()

            assertEquals(0, plainCalls)
            val invalid = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.WorkTypes)
                .map { it.commit }
                .filterIsInstance<StableInvalidToolCall>()
                .single()
            assertEquals("call_namespaced", invalid.callId)
        }

        test("unowned pending calls stop at the state boundary") {
            val storage = InMemoryKodexAgentStorage(testResponsesSettings())
            val state = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse {
                        flowOf(
                            ResponsesStreamEvent.OutputItemDone(
                                outputIndex = 0,
                                item = ResponseItem.FunctionCall(
                                    name = "set_cwd",
                                    arguments = """{"cwd":"dev:/repo"}""",
                                    callId = "call_host_only",
                                ),
                            ),
                            ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = false)),
                        )
                    }
                },
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            state.appendUserMessage(listOf(ContentItem.InputText("Ask the host.")))
            val runtime = RequestOnlyRuntime(state).testToolRuntime()

            runtime.resume()

            val pending = assertIs<KodexAgentStateValue.ToolPending>(state.state.value)
            assertEquals(listOf("call_host_only"), pending.events.map(PendingToolCall::callId))
        }

        test("a throwing tool logs contextual error, converts to failed completion, and does not block another tool in the same batch") {
            var failedCalls = 0
            var successfulCalls = 0
            val rootFailure = IllegalStateException("private failure")
            val failing = ReadMediaTestTool {
                failedCalls++
                throw rootFailure
            }
            val successful = SetCwdTestTool {
                successfulCalls++
                SetCwdWorkspace("test-env", "/ok")
            }
            val recordingLogger = FailureRecordingLogger()
            val storage = InMemoryKodexAgentStorage(testResponsesSettings())
            var requestCount = 0
            val client = mockOpenAiClient {
                createResponse {
                    requestCount++
                    if (requestCount == 1) {
                        flowOf(
                            ResponsesStreamEvent.OutputItemDone(
                                0,
                                ResponseItem.FunctionCall(
                                    name = ReadMediaTools.Name,
                                    arguments = """{"path":"fail.png"}""",
                                    callId = "failed",
                                ),
                            ),
                            ResponsesStreamEvent.OutputItemDone(
                                1,
                                ResponseItem.FunctionCall(
                                    name = "set_cwd",
                                    arguments = """{"cwd":"dev:/ok"}""",
                                    callId = "succeeded",
                                ),
                            ),
                            ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = false)),
                        )
                    } else {
                        flowOf(
                            ResponsesStreamEvent.OutputItemDone(0, assistantMessage()),
                            ResponsesStreamEvent.Completed(Response(id = "response_2", endTurn = true)),
                        )
                    }
                }
            }
            val state = KodexAgentState(
                client = client,
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            state.appendUserMessage(listOf(ContentItem.InputText("Use both tools.")))
            RequestOnlyRuntime(state)
                .testToolRuntime(
                    extraTools = listOf(failing, successful),
                    baseLogger = recordingLogger,
                )
                .resume()

            val workCommits = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.WorkTypes).map { it.commit }
            val failedResult = assertIs<StableReadMedia>(workCommits[0]).result
            assertEquals(StableReadMediaResult.Failure("Tool execution failed."), failedResult)
            assertIs<StableSetCwdResult.Success>(assertIs<StableSetCwd>(workCommits[1]).result)
            assertEquals(1, failedCalls)
            assertEquals(1, successfulCalls)
            assertEquals(2, requestCount)
            val errorEvent = recordingLogger.events.single { it.level == Level.ERROR }
            assertSame(rootFailure, errorEvent.cause)
            assertEquals("Tool execution failed.", errorEvent.message)
        }

        test("a tool that completes itself before throwing is not completed twice") {
            lateinit var state: KodexAgentStateContract
            val tool = ReadMediaTestTool { pending ->
                state.completeToolCall(
                    StableReadMedia(
                        callId = pending.callId,
                        itemId = pending.itemId,
                        arguments = pending.arguments,
                        result = StableReadMediaResult.Success(
                            ReadMediaToolOutput("data:image/png;base64,already", MediaDetail.High),
                        ),
                    ),
                )
                error("failure after completion")
            }
            val storage = InMemoryKodexAgentStorage(testResponsesSettings())
            var requestCount = 0
            val client = mockOpenAiClient {
                createResponse {
                    requestCount++
                    if (requestCount == 1) {
                        flowOf(
                            ResponsesStreamEvent.OutputItemDone(
                                0,
                                ResponseItem.FunctionCall(
                                    name = ReadMediaTools.Name,
                                    arguments = """{"path":"self.png"}""",
                                    callId = "self",
                                ),
                            ),
                            ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = false)),
                        )
                    } else {
                        flowOf(
                            ResponsesStreamEvent.OutputItemDone(0, assistantMessage()),
                            ResponsesStreamEvent.Completed(Response(id = "response_2", endTurn = true)),
                        )
                    }
                }
            }
            state = KodexAgentState(
                client = client,
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            state.appendUserMessage(listOf(ContentItem.InputText("Use the tool.")))
            RequestOnlyRuntime(state).testToolRuntime(listOf(tool)).resume()
            val completed = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.WorkTypes)
                .map { it.commit }
                .filterIsInstance<StableReadMedia>()
            assertEquals(1, completed.size)
            assertEquals(
                StableReadMediaResult.Success(ReadMediaToolOutput("data:image/png;base64,already", MediaDetail.High)),
                completed.single().result,
            )
            assertEquals(2, requestCount)
        }

        test("persistence failure propagates with the original execution failure") {
            val executionFailure = IllegalStateException("tool failure")
            val persistenceFailure = IllegalStateException("storage failure")
            val tool = ReadMediaTestTool { throw executionFailure }
            val storage = InMemoryKodexAgentStorage(testResponsesSettings())
            var requestCount = 0
            val client = mockOpenAiClient {
                createResponse {
                    requestCount++
                    flowOf(
                        ResponsesStreamEvent.OutputItemDone(
                            0,
                            ResponseItem.FunctionCall(
                                name = ReadMediaTools.Name,
                                arguments = """{"path":"fail.png"}""",
                                callId = "call",
                            ),
                        ),
                        ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = false)),
                    )
                }
            }
            val state = KodexAgentState(
                client = client,
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            state.appendUserMessage(listOf(ContentItem.InputText("Use the tool.")))
            val layer = object : ResumableAgentLayer, KodexAgentStateContract by state {
                override suspend fun resume() = RequestOnlyRuntime(state).resume()

                override suspend fun completeToolCall(completed: AgentCommit.CompletedTool): Int {
                    throw persistenceFailure
                }
            }
            val failure = assertFailsWith<IllegalStateException> { layer.testToolRuntime(listOf(tool)).resume() }
            assertSame(persistenceFailure, failure)
            assertTrue(failure.suppressedExceptions.any { it === executionFailure })
            assertEquals(1, requestCount)
        }

        test("tool cancellation propagates and does not run the next tool") {
            var otherCalls = 0
            val cancellation = CancellationException("cancel tool")
            val failing = ReadMediaTestTool { throw cancellation }
            val successful = SetCwdTestTool {
                otherCalls++
                SetCwdWorkspace("test-env", "/ok")
            }
            val storage = InMemoryKodexAgentStorage(testResponsesSettings())
            val client = mockOpenAiClient {
                createResponse {
                    flowOf(
                        ResponsesStreamEvent.OutputItemDone(
                            0,
                            ResponseItem.FunctionCall(
                                name = ReadMediaTools.Name,
                                arguments = """{"path":"cancel.png"}""",
                                callId = "cancelled",
                            ),
                        ),
                        ResponsesStreamEvent.OutputItemDone(
                            1,
                            ResponseItem.FunctionCall(
                                name = "set_cwd",
                                arguments = """{"cwd":"dev:/ok"}""",
                                callId = "untouched",
                            ),
                        ),
                        ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = false)),
                    )
                }
            }
            val state = KodexAgentState(
                client = client,
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            state.appendUserMessage(listOf(ContentItem.InputText("Use both tools.")))
            assertEquals(
                cancellation,
                assertFailsWith<CancellationException> {
                    RequestOnlyRuntime(state).testToolRuntime(listOf(failing, successful)).resume()
                },
            )
            assertEquals(0, otherCalls)
            assertTrue(storage.stableHistoryItems().filterIsInstance<ResponseItem.FunctionCallOutput>().isEmpty())
        }

        test("direct tool execution preserves handler input and successful output") {
            val handledCalls = mutableListOf<PendingReadMedia>()
            val tool = ReadMediaTestTool { pending ->
                handledCalls += pending
                "original"
            }
            val call = ResponseItem.FunctionCall(
                name = ReadMediaTools.Name,
                arguments = """{"path":"before.png"}""",
                callId = "call_hooked",
            )
            val storage = InMemoryKodexAgentStorage(testResponsesSettings())
            var requestCount = 0
            val client = mockOpenAiClient {
                createResponse {
                    requestCount += 1
                    when (requestCount) {
                        1 -> flowOf(
                            ResponsesStreamEvent.OutputItemDone(0, call),
                            ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = false)),
                        )

                        2 -> flowOf(
                            ResponsesStreamEvent.OutputItemDone(0, assistantMessage()),
                            ResponsesStreamEvent.Completed(Response(id = "response_2", endTurn = true)),
                        )

                        else -> error("Unexpected request count $requestCount.")
                    }
                }
            }
            val state = KodexAgentState(
                client = client,
                storage = storage,
                contextSettings = TestAgentContextSettings,
            )
            state.appendUserMessage(listOf(ContentItem.InputText("Use the tool.")))
            val runtime = RequestOnlyRuntime(state).testToolRuntime(listOf(tool))

            assertEquals(Unit, runtime.resume())

            assertEquals(
                ReadMediaToolArguments(path = "before.png"),
                handledCalls.single().arguments,
            )
            val completed = storage.getCommitsIn(0..storage.latestIndex(), AgentCommitType.WorkTypes)
                .map { it.commit }
                .filterIsInstance<StableReadMedia>()
                .single()
            assertEquals(
                StableReadMediaResult.Success(ReadMediaToolOutput("data:image/png;base64,original", MediaDetail.High)),
                completed.result,
            )
        }

        test("custom tool uses the latest cwd and preserves original input") {
            val initialRoot = Path(
                SystemTemporaryDirectory,
                "codex-tool-runtime-initial-${Random.nextLong()}",
            )
            val updatedRoot = Path(
                SystemTemporaryDirectory,
                "codex-tool-runtime-updated-${Random.nextLong()}",
            )
            SystemCoroutineFileSystem.createDirectories(initialRoot)
            SystemCoroutineFileSystem.createDirectories(updatedRoot)
            val patch = """
                *** Begin Patch
                *** Add File: hook.txt
                +hook input
                *** End Patch
            """.trimIndent()
            val call = ResponseItem.CustomToolCall(
                callId = "call_patch",
                name = "apply_patch",
                input = patch,
            )
            val initialSettings = testResponsesSettings(
                model = OpenAiModelId("test-model"),
                cwd = initialRoot.toString(),
            )
            val fixture = testStateWithCalls(
                settings = initialSettings,
                call,
            )
            try {
                val runtime = RequestOnlyRuntime(fixture.state).testToolRuntime()
                fixture.state.updateSettings(initialSettings.copy(cwd = initialSettings.cwd.copy(path = updatedRoot.toString())))

                runtime.resume()

                assertEquals(null, SystemCoroutineFileSystem.metadataOrNull(Path(initialRoot, "hook.txt")))
                assertEquals(
                    "hook input\n",
                    SystemCoroutineFileSystem.readString(Path(updatedRoot, "hook.txt")),
                )
                val completed = fixture.state.storage.getCommitsIn(
                    0..fixture.state.latestIndex.value,
                    AgentCommitType.WorkTypes,
                )
                    .map { it.commit }
                    .filterIsInstance<StablePatch>()
                    .single()
                assertIs<StablePatchToolExecutionResult.Success>(completed.result)
            } finally {
                deleteRecursively(initialRoot)
                deleteRecursively(updatedRoot)
            }
        }

        test("exec command and failed exec command persist independent completions") {
            val execCall = ResponseItem.FunctionCall(
                name = "exec_command",
                arguments = "{\"cmd\":\"daemon fixture command\",\"name\":\"Exercise command completion\",\"yield_time_ms\":250}",
                callId = "call_exec",
            )
            val failedExecCall = ResponseItem.FunctionCall(
                name = "exec_command",
                arguments = "{\"cmd\":\"   \",\"name\":\"Check blank command failure\",\"yield_time_ms\":250}",
                callId = "call_failed_exec",
            )
            val fixture = testStateWithCalls(calls = arrayOf(execCall, failedExecCall))

            val runtime = RequestOnlyRuntime(fixture.state).testToolRuntime()
            assertEquals(Unit, runtime.resume())

            val outputs = fixture.state.storage.stableHistoryItems()
                .filterIsInstance<ResponseItem.ToolCallOutput>()
            assertEquals(listOf("call_exec", "call_failed_exec"), outputs.map { it.callId })
            val completed = fixture.state.storage.getCommitsIn(
                0..fixture.state.latestIndex.value,
                AgentCommitType.WorkTypes,
            )
                .map { it.commit }
                .filterIsInstance<StableCommandExecution>()
            assertIs<StableCommandExecutionResult.Output>(completed.single { it.callId == "call_exec" }.result)
            assertIs<StableCommandExecutionResult.Failure>(completed.single { it.callId == "call_failed_exec" }.result)
            assertEquals(KodexAgentStateValue.AssistantMessage, fixture.state.state.value)
        }

        test("invalid pending calls complete without invoking their ordinary handler") {
            val malformedExecCall = ResponseItem.FunctionCall(
                name = UnifiedExecTools.ExecCommandName,
                arguments = """{"cmd":""",
                callId = "call_invalid",
            )
            val missingYieldExecCall = ResponseItem.FunctionCall(
                name = UnifiedExecTools.ExecCommandName,
                arguments = """{"cmd":"echo should-not-run","name":"Check missing yield"}""",
                callId = "call_exec_missing_yield",
            )
            val missingNameExecCall = ResponseItem.FunctionCall(
                name = UnifiedExecTools.ExecCommandName,
                arguments = """{"cmd":"echo should-not-run","yield_time_ms":250}""",
                callId = "call_exec_missing_name",
            )
            val retiredToolSearchCall = ResponseItem.ClientToolSearchCall(
                callId = "call_retired_search",
                arguments = buildJsonObject { put("query", JsonPrimitive("dynamic")) },
            )
            val invalidCalls: List<ResponseItem.ToolCall> = listOf(
                malformedExecCall,
                missingYieldExecCall,
                retiredToolSearchCall,
                missingNameExecCall,
            )
            val fixture = testStateWithCalls(
                calls = invalidCalls.toTypedArray(),
            )

            RequestOnlyRuntime(fixture.state)
                .testToolRuntime()
                .resume()

            val workEvents = fixture.state.storage.getCommitsIn(
                0..fixture.state.latestIndex.value,
                AgentCommitType.WorkTypes,
            )
                .map { it.commit }
            assertTrue(workEvents.filterIsInstance<StableCommandExecution>().isEmpty())
            val completed = workEvents.filterIsInstance<StableInvalidToolCall>()
            assertEquals(
                listOf("call_invalid", "call_exec_missing_yield", "call_retired_search", "call_exec_missing_name"),
                completed.map { it.callId },
            )
            assertEquals(
                InvalidToolInvocation.Function(
                    name = malformedExecCall.name,
                    arguments = malformedExecCall.arguments,
                ),
                completed[0].invocation,
            )
            assertEquals(
                InvalidToolInvocation.Function(
                    name = "tool_search",
                    arguments = """{"query":"dynamic"}""",
                ),
                completed[2].invocation,
            )
            assertEquals("`name` must be nonblank, single-line text.", completed[3].message)
            assertEquals(KodexAgentStateValue.AssistantMessage, fixture.state.state.value)
        }

        test("update plan is handled by the ordinary tool runtime") {
            val plan = UpdatePlanArgs(
                explanation = "Start implementation.",
                plan = listOf(PlanItemArg("Implement runtime", StepStatus.InProgress)),
            )
            val call = ResponseItem.FunctionCall(
                name = PlanTools.Name,
                arguments = OpenAiJsonCodec.encodeToString(plan),
                callId = "call_plan",
            )
            val fixture = testStateWithCalls(calls = arrayOf(call))

            RequestOnlyRuntime(fixture.state)
                .testToolRuntime()
                .resume()

            assertEquals(plan, fixture.state.storage.getSettingsAt(fixture.state.storage.latestIndex()).plan)
            val completed = fixture.state.storage.getCommitsIn(
                0..fixture.state.latestIndex.value,
                AgentCommitType.IndexTypes,
            )
                .map { it.commit }
                .filterIsInstance<StablePlanUpdate>()
                .single()
            assertEquals(plan, completed.arguments)
            assertEquals(
                listOf("call_plan"),
                fixture.state.storage.stableHistoryItems()
                    .filterIsInstance<ResponseItem.ToolCallOutput>()
                    .map { it.callId },
            )
            assertEquals(KodexAgentStateValue.AssistantMessage, fixture.state.state.value)
        }
    }
}

private class ToolRuntimeTestContext(
    scope: CoroutineScope,
) : CoroutineScope by scope {
    fun ResumableAgentLayer.testToolRuntime(
        extraTools: List<Tool> = emptyList(),
        baseLogger: KLogger = TestLogger,
    ): ResumableAgentLayer {
        val tools = buildList {
            add(
                ApplyPatchTool(
                    ApplyPatchToolClient(
                        workingDirectoryProvider = { Path(storage.getSettingsAt(storage.latestIndex()).cwd.path) },
                    ),
                ),
            )
            add(updatePlanTool())
            add(UnifiedExecTools.createTool(TestDaemonExecClient))
            addAll(extraTools)
        }
        coroutineContext.job.invokeOnCompletion {
            tools.asReversed().forEach { tool -> runCatching { tool.close() } }
        }
        val dispatcher = KodexToolRuntime(
            state = this,
            completeToolCall = ::completeToolCall,
            tools = tools,
            logger = baseLogger
                .global()
                .session(storage.agentId?.value)
                .agent(),
        )
        return object : ResumableAgentLayer by this {
            override suspend fun resume() {
                while (true) {
                    val pending = state.value as? KodexAgentStateValue.ToolPending ?: run {
                        this@testToolRuntime.resume()
                        state.value as? KodexAgentStateValue.ToolPending ?: return
                    }
                    dispatcher.handlePendingTools(pending)
                    if (state.value is KodexAgentStateValue.ToolPending) return
                }
            }
        }
    }
}

private interface ResumableAgentLayer : KodexAgentStateContract {
    suspend fun resume()
}

private class RequestOnlyRuntime(
    private val delegate: KodexAgentStateContract,
) : ResumableAgentLayer, KodexAgentStateContract by delegate {
    override suspend fun resume() {
        while (true) {
            if (state.value is KodexAgentStateValue.ToolPending) return
            when (requestResponseApi()) {
                RequestFinish.Continue,
                RequestFinish.Retryable,
                -> Unit

                RequestFinish.Finish -> return
            }
        }
    }
}

private object TestDaemonExecClient : UnifiedExecClient {
    override val activeSessions = MutableStateFlow<Map<Int, UnifiedExecProcessSession>>(emptyMap())

    override suspend fun execCommand(arguments: ExecCommandArguments): UnifiedExecOutput {
        if (arguments.command.isBlank()) throw UnifiedExecToolException("Process command must not be blank.")
        return UnifiedExecOutput("test-chunk", 0.0, exitCode = 0, originalTokenCount = 2, output = "daemon output")
    }

    override fun close(): Unit = Unit
}

private class ReadMediaTestTool(
    private val handler: suspend (PendingReadMedia) -> String = { "done" },
) : Tool {
    override val spec: ToolSpec = ResponsesApiTool(
        name = ReadMediaTools.Name,
        description = "read_media test tool",
        parameters = PropertyBuilder().obj { additionalProperties = false },
    )

    override suspend fun handle(pending: PendingToolCall): AgentCommit.CompletedTool {
        val mediaPending = assertIs<PendingReadMedia>(pending)
        return StableReadMedia(
            callId = mediaPending.callId,
            itemId = mediaPending.itemId,
            arguments = mediaPending.arguments,
            result = StableReadMediaResult.Success(
                ReadMediaToolOutput("data:image/png;base64,${handler(mediaPending)}", MediaDetail.High),
            ),
        )
    }

    override fun close(): Unit = Unit
}

private class SetCwdTestTool(
    private val handler: suspend (PendingSetCwd) -> SetCwdWorkspace = { SetCwdWorkspace("test-env", "/ok") },
) : Tool {
    override val spec: ToolSpec = ResponsesApiTool(
        name = "set_cwd",
        description = "set_cwd test tool",
        parameters = PropertyBuilder().obj { additionalProperties = false },
    )

    override suspend fun handle(pending: PendingToolCall): AgentCommit.CompletedTool {
        val cwdPending = assertIs<PendingSetCwd>(pending)
        val updated = handler(cwdPending)
        return StableSetCwd(
            callId = cwdPending.callId,
            itemId = cwdPending.itemId,
            target = updated,
            result = StableSetCwdResult.Success(updated = updated),
        )
    }

    override fun close(): Unit = Unit
}

private data class ToolCallTestState(
    val state: KodexAgentStateContract,
    val client: OpenAiClient,
)

private suspend fun CoroutineScope.testStateWithCalls(
    settings: KodexAgentSettings = testResponsesSettings(),
    vararg calls: ResponseItem.ToolCall,
): ToolCallTestState {
    var requestCount = 0
    val client = mockOpenAiClient {
        createResponse {
            val call = calls.getOrNull(requestCount)
            requestCount += 1
            if (call != null) {
                flowOf(
                    ResponsesStreamEvent.OutputItemDone(0, call),
                    ResponsesStreamEvent.Completed(
                        Response(id = "response_$requestCount", endTurn = false),
                    ),
                )
            } else {
                flowOf(
                    ResponsesStreamEvent.OutputItemDone(0, assistantMessage()),
                    ResponsesStreamEvent.Completed(
                        Response(id = "response_$requestCount", endTurn = true),
                    ),
                )
            }
        }
    }
    val state = KodexAgentState(
        client = client,
        storage = InMemoryKodexAgentStorage(settings),
        contextSettings = TestAgentContextSettings,
    )
    state.appendUserMessage(listOf(ContentItem.InputText("Use the tool.")))
    return ToolCallTestState(state, client)
}

private fun assistantMessage(): ResponseItem.Message =
    ResponseItem.Message(
        role = MessageRole.Assistant,
        content = listOf(ContentItem.OutputText("Done.")),
    )

private suspend fun KodexAgentStorage.stableHistoryItems(): List<ResponseItem.HistoryItem> =
    getCommitsIn(0..latestIndex(), AgentCommitType.CleanEventTypes)
        .flatMap { it.commit.toResponseHistoryItems() }

private suspend fun deleteRecursively(path: Path) {
    val metadata = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
    if (metadata.isDirectory) {
        SystemCoroutineFileSystem.list(path).forEach { child -> deleteRecursively(child) }
    }
    SystemCoroutineFileSystem.delete(path, mustExist = false)
}

private val TestLogger = KotlinLogging.logger {}
