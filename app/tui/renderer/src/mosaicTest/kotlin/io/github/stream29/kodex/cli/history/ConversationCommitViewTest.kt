package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.MosaicSnapshots
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecutionAction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.app.agent.contract.AgentShellSession
import io.github.stream29.kodex.app.agent.contract.AgentShellSessionRegistry
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputPayload
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestionOption
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecOutput
import io.github.stream29.kodex.tool.unifiedexec.WriteStdinArguments
import io.github.stream29.kodex.utils.applypatch.Patch
import io.github.stream29.kodex.utils.applypatch.UpdateFileChunk
import io.github.stream29.kodex.utils.applypatch.UpdateFileHunk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

val cleanEventViewTest by testSuite {
    test("stableMessagesRenderTheirOwnCleanModelContent") {
        runMosaicTest {
            assertEquals(
                "Assistant\nhello",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(40)) {
                        StableAssistantMessage(
                            content = listOf(ContentItem.OutputText("hello")),
                        ).render()
                    }
                }
                },
            )

            assertEquals(
                "Agent root → child\ndelivered",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(40)) {
                        StableAgentMessage(
                            author = "root",
                            recipient = "child",
                            content = listOf(AgentMessageInputContent.InputText("delivered")),
                        ).render()
                    }
                }
                },
            )
        }
    }

    test("stableHeadersRenderElapsedWithoutAllowingLongTitlesToDisplaceIt") {
        val elapsed = 1_500.milliseconds
        val tool = StableFallbackJsonTool(
            callId = "call",
            name = "very-long-tool-name",
            arguments = JsonObject(emptyMap()),
            result = JsonPrimitive("done"),
            success = true,
        )
        val plan = io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate(
            callId = "plan",
            arguments = UpdatePlanArgs(plan = emptyList()),
        )

        runMosaicTest {
            assertEquals(
                "Assistant +1.5s\nhello",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(40)) {
                        StableAssistantMessage(
                            content = listOf(ContentItem.OutputText("hello")),
                        ).render(
                            shellSessions = null,
                            expansion = null,
                            elapsed = elapsed,
                        )
                    }
                }
                },
            )

            assertEquals(
                "> very-long-tool-name +1.5s",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(40)) {
                        tool.render(
                            shellSessions = null,
                            expansion = null,
                            elapsed = elapsed,
                        )
                    }
                }
                },
            )

            assertEquals(
                "> ver... +1.5s",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(14)) {
                        tool.render(
                            shellSessions = null,
                            expansion = null,
                            elapsed = elapsed,
                        )
                    }
                }
                },
            )

            assertEquals(
                "• Update Plan +1.5s\n  └ (no steps provided)",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(40)) {
                        plan.render(
                            shellSessions = null,
                            expansion = null,
                            elapsed = elapsed,
                        )
                    }
                }
                },
            )

            assertEquals(
                "Context compacted +1.5s",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(40)) {
                        StableContextCompaction(
                            encryptedContent = "encrypted",
                        ).render(
                            shellSessions = null,
                            expansion = null,
                            elapsed = elapsed,
                        )
                    }
                }
                },
            )
        }
    }

    test("elapsedRoundsToMillisecondsBeforeUsingDefaultDurationFormatting") {
        runMosaicTest {
            assertEquals(
                "Assistant +1.501s\nhello",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(40)) {
                        StableAssistantMessage(
                            content = listOf(ContentItem.OutputText("hello")),
                        ).render(
                            shellSessions = null,
                            expansion = null,
                            elapsed = 1_500_600_000.nanoseconds,
                        )
                    }
                }
                },
            )
        }
    }

    test("assistantPhaseDoesNotChangeTheAssistantHeader") {
        runMosaicTest {
            assertEquals(
                "Assistant\nhello",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(40)) {
                        StableAssistantMessage(
                            content = listOf(ContentItem.OutputText("hello")),
                            phase = MessagePhase.Commentary,
                        ).render()
                    }
                }
                },
            )
        }
    }

    test("unknownToolUsesItsRawNameAndDefersPayloadDetails") {
        val event = StableFallbackJsonTool(
            callId = "call",
            name = "demo",
            arguments = JsonObject(emptyMap()),
            result = JsonPrimitive("done"),
            success = true,
        )

        runMosaicTest {
            val collapsed = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(40)) { event.render() }
            }
            }
            assertEquals("> demo", collapsed)

            val expanded = clickFirstRow()
            assertTrue("v demo" in expanded)
            assertTrue("Tool: demo" in expanded)
            assertTrue("> Arguments" in expanded)
            assertTrue("> Result" in expanded)
            assertFalse("Arguments: {}" in expanded)
            assertFalse("Result: done" in expanded)

            val arguments = clickRow(2)
            assertTrue("v Arguments" in arguments)
            assertTrue("Arguments: {}" in arguments)
        }
    }

    test("acpToolCallRendersTitleBeforeAndAfterCompletion") {
        val pending = PendingAcpToolCall(
            toolCallId = "pending-acp",
            title = "Searching repository\nfor matching files",
            kind = "search",
            status = "in_progress",
        )
        val stable = StableAcpToolCall(
            toolCallId = "stable-acp",
            title = "Search repository",
            kind = "search",
            status = "completed",
            summary = "Found 3 matches",
        )

        runMosaicTest {
            assertEquals(
                "> Search repository for matching files",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(60)) { pending.render() }
                }
                },
            )
            assertEquals(
                "> Search repository",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(60)) { stable.render() }
                }
                },
            )
        }
    }

    test("command disclosure shows intent and keeps the raw command in details") {
        val event = StableCommandExecution(
            callId = "command",
            action = StableCommandExecutionAction.ExecCommand(
                ExecCommandArguments(command = "pwd", name = "确认工作目录 🧪", yieldTimeMillis = 10_000),
            ),
            result = StableCommandExecutionResult.Output(
                UnifiedExecOutput(
                    chunkId = "chunk",
                    wallTimeSeconds = 0.1,
                    exitCode = 0,
                    originalTokenCount = 1,
                    output = "/workspace",
                ),
            ),
        )

        runMosaicTest {
            val collapsed = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(60)) { event.render() }
            }
            }
            assertEquals("> 确认工作目录 🧪", collapsed)
            assertFalse("exec_command" in collapsed)
            assertFalse("pwd" in collapsed)

            val expanded = clickFirstRow()
            assertTrue("\nexec_command; yield_time_ms=10000\n" in expanded)
            assertFalse("> Arguments" in expanded)
            assertTrue("\ncmd:\npwd\n" in expanded)
            assertTrue("output(exit_code=0; wall_time=0.1s;" in expanded)
            assertTrue("/workspace" in expanded)
        }
    }

    test("commandToolSummaryEllipsizesToAvailableHistoryWidth") {
        val event = StableCommandExecution(
            callId = "command",
            action = StableCommandExecutionAction.ExecCommand(
                ExecCommandArguments(command = "pwd", name = "A你B".repeat(30), yieldTimeMillis = 10_000),
            ),
            result = StableCommandExecutionResult.Output(
                UnifiedExecOutput(
                    chunkId = "chunk",
                    wallTimeSeconds = 0.1,
                    exitCode = 0,
                    originalTokenCount = 1,
                    output = "",
                ),
            ),
        )
        var width by mutableIntStateOf(140)

        runMosaicTest {
            val collapsed = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(width)) { event.render() }
            }
            }
            assertEquals("> ${"A你B".repeat(30)}", collapsed)

            width = 42
            val narrow = awaitSnapshot()
            assertTrue(narrow.startsWith("> ${"A你B".repeat(8)}"))
            assertTrue(narrow.endsWith("..."))
        }
    }

    test("recordedCommandDoesNotObserveLiveProcessCompletionOrRegistryRemoval") {
        val terminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        val session = TestUnifiedExecProcessSession(
            sessionId = 7,
            arguments = ExecCommandArguments(command = "sleep 5", name = "Check background exit", yieldTimeMillis = 10_000),
        )
        val event = StableCommandExecution(
            callId = "command",
            action = StableCommandExecutionAction.ExecCommand(session.arguments),
            result = StableCommandExecutionResult.Output(
                UnifiedExecOutput(
                    chunkId = "chunk",
                    wallTimeSeconds = 0.1,
                    terminalId = terminal,
                    originalTokenCount = 0,
                    output = "",
                ),
            ),
        )
        val registry = object : AgentShellSessionRegistry {
            override val activeSessions = MutableStateFlow(mapOf<Int, AgentShellSession>(7 to session))
        }
        var width by mutableIntStateOf(100)

        runMosaicTest {
            assertEquals(
                "> Check background exit",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(width)) { event.render(registry) }
                }
                },
            )

            session.completed.value = true
            width = 101 // Request a draw without relying on a forbidden live-state subscription.
            assertEquals("> Check background exit", awaitSnapshot())

            val expanded = clickFirstRow()
            assertTrue("output(terminal_id=${terminal.value}; wall_time=0.1s; original_token_count=0):" in expanded, expanded)
            assertFalse("Process" in expanded)
            assertFalse("session" in expanded)
            registry.activeSessions.value = emptyMap()
            width = 102
            assertEquals(expanded, awaitSnapshot())
        }
    }

    test("commandWithoutAnObservableSessionDoesNotClaimToBeRunning") {
        val event = StableCommandExecution(
            callId = "command",
            action = StableCommandExecutionAction.ExecCommand(
                ExecCommandArguments(command = "sleep 5", name = "Check background exit", yieldTimeMillis = 10_000),
            ),
            result = StableCommandExecutionResult.Output(
                UnifiedExecOutput(
                    chunkId = "chunk",
                    wallTimeSeconds = 0.1,
                    terminalId = EnvironmentTerminalRef.random(),
                    originalTokenCount = 0,
                    output = "",
                ),
            ),
        )

        runMosaicTest {
            assertEquals(
                "> Check background exit",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(60)) { event.render() }
                }
                },
            )
        }
    }

    test("writeStdinUsesOnlyItsOwnRecordedPoll") {
        val session = TestUnifiedExecProcessSession(
            sessionId = 7,
            arguments = ExecCommandArguments(command = "tail -f build.log", name = "Follow build log", yieldTimeMillis = 10_000),
        )
        val event = StableCommandExecution(
            callId = "write",
            action = StableCommandExecutionAction.WriteStdin(
                WriteStdinArguments(sessionId = session.sessionId, yieldTimeMillis = 250),
            ),
            result = StableCommandExecutionResult.Output(
                UnifiedExecOutput(
                    chunkId = "chunk",
                    wallTimeSeconds = 0.1,
                    terminalId = EnvironmentTerminalRef.random(),
                    originalTokenCount = 0,
                    output = "",
                ),
            ),
        )

        runMosaicTest {
            val collapsed = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(60)) { event.render() }
            }
            }
            assertEquals("> Poll terminal output", collapsed)
            assertFalse("write_stdin" in collapsed)

            val expanded = clickFirstRow()
            assertTrue("\nwrite_stdin; yield_time_ms=250\n" in expanded)
            assertFalse("> Arguments" in expanded)
            assertFalse("tail -f build.log" in expanded)
            assertFalse("session" in expanded)
        }
    }

    test("planRendersAsAnInlineChecklist") {
        val event = io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate(
            callId = "plan",
            arguments = UpdatePlanArgs(
                explanation = "Current plan",
                plan = listOf(
                    PlanItemArg("Inspect the current renderer", StepStatus.Completed),
                    PlanItemArg("Implement the checklist", StepStatus.InProgress),
                    PlanItemArg("Verify the history view", StepStatus.Pending),
                ),
            ),
        )

        runMosaicTest {
            val rendered = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(48)) { event.render() }
            }
            }
            assertEquals(
                """
                • Update Plan
                  └ Current plan
                    [x] Inspect the current renderer
                    [>] Implement the checklist
                    [ ] Verify the history view
                """.trimIndent(),
                rendered,
            )
            assertFalse("Plan:" in rendered)
            assertFalse("Arguments" in rendered)
            assertFalse("update_plan" in rendered)
        }
    }

    test("pendingPlanRendersAsAnInlineChecklist") {
        val event = PendingPlanUpdate(
            callId = "plan",
            arguments = UpdatePlanArgs(
                plan = listOf(PlanItemArg("Implement the checklist", StepStatus.InProgress)),
            ),
        )

        runMosaicTest {
            assertEquals(
                "• Updating Plan\n  └ [>] Implement the checklist",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(48)) { event.render() }
                }
                },
            )
        }
    }

    test("requestUserInputRedactsSecretAnswers") {
        val arguments = RequestUserInputArgs(
            questions = listOf(
                RequestUserInputQuestion(
                    id = "password",
                    header = "Password",
                    question = "Enter password",
                    isSecret = true,
                ),
            ),
        )
        val event = StableAskUserEvent(
            askId = AskId(1),
            arguments = arguments,
            response = RequestUserInputResponse(
                answers = mapOf("password" to RequestUserInputAnswer(listOf("correct horse"))),
            ),
        )

        runMosaicTest {
            val rendered = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(60)) { event.render() }
            }
            }
            assertEquals(
                "Password: Enter password\n  > [hidden]",
                rendered,
            )
            assertFalse("correct horse" in rendered)
        }
    }

    test("completedRequestUserInputRendersOtherAsReadOnlyFreeForm") {
        val event = StableAskUserEvent(
            askId = AskId(1),
            arguments = RequestUserInputArgs(
                questions = listOf(
                    RequestUserInputQuestion(
                        id = "layout",
                        header = "Layout",
                        question = "Which layout should be used?",
                        isOther = true,
                        options = listOf(
                            RequestUserInputQuestionOption("Compact", "Use less space"),
                        ),
                    ),
                ),
            ),
            response = RequestUserInputResponse(
                answers = mapOf(
                    "layout" to RequestUserInputAnswer(listOf("user_note: Dense")),
                ),
            ),
        )

        runMosaicTest {
            assertEquals(
                "Layout: Which layout should be used?\n[● Other]\n  > Dense",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(60)) { event.render() }
                }
                },
            )
        }
    }

    test("reasoningRendersCompactThinkHeaderWithoutPrivateContent") {
        val event = StableReasoning(
            ResponseItem.Reasoning(
                summary = listOf(ReasoningItemReasoningSummary.SummaryText("short summary")),
                content = listOf(ReasoningItemContent.ReasoningText("private full reasoning")),
            ),
        )

        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(60)) { event.render() }
                }
            }
            assertEquals("Think", snapshot)
            assertFalse("private full reasoning" in snapshot)
        }
    }

    test("unstableEventsRenderFromTheirOwnRoot") {
        val event = PendingAcpToolCall(
            toolCallId = "call",
            title = "Running demo",
            status = "in_progress",
        )

        runMosaicTest {
            val snapshot = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(40)) { event.render() }
            }
            }
            assertEquals("> Running demo", snapshot)
        }
    }

    test("patchEventsKeepTheDedicatedPatchRenderer") {
        val diff = Patch(
            patch = "",
            hunks = listOf(
                UpdateFileHunk(
                    path = "file.txt",
                    chunks = listOf(
                        UpdateFileChunk(
                            oldLines = listOf("old"),
                            newLines = listOf("new"),
                        ),
                    ),
                ),
            ),
        )
        val event = PendingPatch(callId = "patch", diff = diff)

        runMosaicTest {
            val collapsed = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(40)) { event.render() }
            }
            }
            assertEquals("> Editing file.txt", collapsed)
            assertFalse("apply_patch" in collapsed)

            val expanded = clickFirstRow()
            assertTrue("\napply_patch\n" in expanded)
            assertFalse("> Changes" in expanded)
            assertTrue("M file.txt" in expanded)
            assertTrue("- old" in expanded)
            assertTrue("+ new" in expanded)
        }
    }

    test("toolHeadersUseColorInsteadOfTextualStatus") {
        val running = PendingAcpToolCall(
            toolCallId = "running",
            title = "demo",
            status = "in_progress",
        )
        val waiting = running.copy(toolCallId = "waiting", status = "pending")
        val succeeded = StableFallbackJsonTool(
            callId = "succeeded",
            name = "demo",
            arguments = JsonObject(emptyMap()),
            result = JsonPrimitive("done"),
            success = true,
        )
        val failed = StableFallbackJsonTool(
            callId = "failed",
            name = "demo",
            arguments = JsonObject(emptyMap()),
            result = JsonPrimitive("error"),
            success = false,
        )

        runMosaicTest(MosaicSnapshots) {
            val active = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(40)) { running.render() }
            }
            }.draw().render(
                ansiLevel = AnsiLevel.TRUECOLOR,
                supportsKittyUnderlines = false,
            )
            assertTrue("38;2;218;226;255" in active)
            assertFalse("running" in active)
            val pending = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(40)) { waiting.render() }
                }
            }.draw().render(AnsiLevel.TRUECOLOR, supportsKittyUnderlines = false)
            assertTrue("38;2;255;207;119" in pending)
            assertFalse("pending" in pending)

            val normal = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(40)) { succeeded.render() }
            }
            }.draw().render(
                ansiLevel = AnsiLevel.TRUECOLOR,
                supportsKittyUnderlines = false,
            )
            assertTrue("38;2;255;255;255" in normal)
            assertFalse("succeeded" in normal)

            val failure = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(40)) { failed.render() }
            }
            }.draw().render(
                ansiLevel = AnsiLevel.TRUECOLOR,
                supportsKittyUnderlines = false,
            )
            assertTrue("38;2;255;0;0" in failure)
            assertFalse("failed" in failure)
        }
    }

}

private class TestUnifiedExecProcessSession(
    override val sessionId: Int,
    override val arguments: ExecCommandArguments,
) : AgentShellSession {
    override val completed: MutableStateFlow<Boolean> = MutableStateFlow(false)
    override val exitCode = MutableStateFlow<Int?>(null)
    override suspend fun readOutput(offset: ULong, limit: UInt): Nothing = error("Unexpected shell read")

    override fun close() = Unit
}

private suspend fun TestMosaic<String>.clickFirstRow(): String {
    return clickRow(0)
}

private suspend fun TestMosaic<String>.clickRow(row: Int): String = kotlinx.coroutines.withTimeout(5_000) {
    sendMouseEvent(MouseEvent(0, row, MouseEvent.Type.Press, MouseEvent.Button.Left))
    awaitSnapshot()
    sendMouseEvent(MouseEvent(0, row, MouseEvent.Type.Release, MouseEvent.Button.Left))
    // A draw can still reflect the press; wait for the clicked row to actually expand.
    var snapshot: String
    do {
        snapshot = awaitSnapshot()
    } while (snapshot.lineSequence().elementAtOrNull(row)?.trimStart()?.startsWith("v ") != true)
    snapshot
}
