package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.jakewharton.mosaic.focus.focusable
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.MosaicSnapshots
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Box
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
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
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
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
    test("tool detail disclosure inverts when focused by Tab") {
        runMosaicTest(MosaicSnapshots) {
            setContentAndSnapshot {
                Column(Modifier.width(40)) {
                    Text("Before details", Modifier.focusable(autoFocus = true))
                    ToolEventDetailsScope(TextStyle.Dim).section("Tool details") { Text("detail body") }
                }
            }
            sendKeyEvent(KeyboardEvent(9))
            var focused = draw().render(AnsiLevel.TRUECOLOR, false)
            repeat(8) {
                if ("\u001B[7m> Tool details" in focused) return@repeat
                kotlinx.coroutines.withTimeoutOrNull(100) { awaitSnapshot() }
                focused = draw().render(AnsiLevel.TRUECOLOR, false)
            }
            assertTrue("\u001B[7m> Tool details" in focused, focused)
            sendKeyEvent(KeyboardEvent(13))
            var opened = draw().render(AnsiLevel.NONE, false)
            repeat(8) {
                if ("detail body" in opened) return@repeat
                kotlinx.coroutines.withTimeoutOrNull(100) { awaitSnapshot() }
                opened = draw().render(AnsiLevel.NONE, false)
            }
            assertTrue("detail body" in opened, opened)
        }
    }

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
            assertFalse("{}" in expanded)
            assertFalse("done" in expanded)

            val arguments = clickRow(2)
            assertTrue("v Arguments" in arguments)
            assertTrue("{}" in arguments)
            assertFalse("Arguments: {}" in arguments)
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
        val event = StableSpawnTerminal(
            callId = "command",
            arguments = SpawnTerminalArguments(cmd = "pwd", name = "确认工作目录 🧪", timeout = 10),
            result = StableSpawnTerminalResult.Output(
                SpawnTerminalOutput(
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
            assertFalse("spawn_terminal" in collapsed)
            assertFalse("pwd" in collapsed)

            val expanded = clickFirstRow()
            assertTrue("\nspawn_terminal; timeout=10 seconds\n" in expanded)
            assertFalse("> Arguments" in expanded)
            assertTrue("\ncmd:\npwd\n" in expanded)
            assertTrue("output(exit_code=0; wall_time=0.1s;" in expanded)
            assertTrue("/workspace" in expanded)
        }
    }

    test("commandToolSummaryEllipsizesToAvailableHistoryWidth") {
        val event = StableSpawnTerminal(
            callId = "command",
            arguments = SpawnTerminalArguments(cmd = "pwd", name = "A你B".repeat(30), timeout = 10),
            result = StableSpawnTerminalResult.Output(
                SpawnTerminalOutput(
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

    test("recorded command keeps the historical ref and output metadata") {
        val terminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        val event = StableSpawnTerminal(
            callId = "command",
            arguments = SpawnTerminalArguments(cmd = "sleep 5", name = "Check background exit", timeout = 10),
            result = StableSpawnTerminalResult.Output(
                SpawnTerminalOutput(
                    chunkId = "chunk",
                    wallTimeSeconds = 0.1,
                    terminalId = terminal,
                    originalTokenCount = 0,
                    output = "",
                ),
            ),
        )
        var width by mutableIntStateOf(100)

        runMosaicTest {
            assertEquals(
                "> Check background exit",
                setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(width)) { event.render() }
                }
                },
            )

            width = 101
            assertEquals("> Check background exit", awaitSnapshot())

            val expanded = clickFirstRow()
            assertTrue("output(terminal_id=${terminal.value}; wall_time=0.1s; original_token_count=0):" in expanded, expanded)
            assertFalse("Process" in expanded)
            assertFalse("session" in expanded)
            width = 102
            assertEquals(expanded, awaitSnapshot())
        }
    }

    test("commandWithoutAnObservableSessionDoesNotClaimToBeRunning") {
        val event = StableSpawnTerminal(
            callId = "command",
            arguments = SpawnTerminalArguments(cmd = "sleep 5", name = "Check background exit", timeout = 10),
            result = StableSpawnTerminalResult.Output(
                SpawnTerminalOutput(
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

    test("archivedWriteStdinFallbackRemainsReadable") {
        val event = StableFallbackJsonTool(
            callId = "write",
            name = "write_stdin",
            arguments = JsonObject(mapOf("session_id" to JsonPrimitive(7), "yield_time_ms" to JsonPrimitive(250))),
            result = JsonObject(mapOf("type" to JsonPrimitive("output"), "output" to JsonPrimitive("ok"))),
            success = true,
        )

        runMosaicTest {
            val collapsed = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                Box(Modifier.width(60)) { event.render() }
            }
            }
            assertEquals("> Interact with a terminal session", collapsed)
            assertFalse("write_stdin" in collapsed)

            val expanded = clickFirstRow()
            assertTrue("Tool: write_stdin" in expanded)
            assertTrue("> Arguments" in expanded)
            assertTrue("> Result" in expanded)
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
