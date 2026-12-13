package io.github.stream29.kodex.cli.history

import androidx.compose.runtime.Composable
import com.jakewharton.mosaic.layout.width
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.testing.TestMosaic
import com.jakewharton.mosaic.ui.Box
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolOutput
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

val builtInToolEventViewTest by testSuite {
    test("commandShowsRecordedMetadataWithoutDefaultsOrIdentifiers") {
        val event = commandEvent(
            SpawnTerminalArguments(
                cmd = "printf hello",
                name = "Print greeting",
                timeout = 10,
                workdir = "/repo",
                maxOutputTokens = 42,
            ),
        )
        runMosaicTest {
            val text = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { ExpandedEvent(event) }
            }
            assertTrue("spawn_terminal; cwd=/repo; timeout=10 seconds; max_output_tokens=42" in text)
            assertTrue("output(exit_code=0; wall_time=0.0s; original_token_count=0):" in text)
            assertTrue("[output truncated]" in text)
            listOf("chunk-secret", "session_id", "Arguments", "Result", "tty=false").forEach {
                assertFalse(it in text, it)
            }
        }
    }

    test("onlyKnownInputDefaultsAreOmitted") {
        assertEquals(
            "spawn_terminal; timeout=10 seconds",
            SpawnTerminalArguments("pwd", name = "Check cwd", timeout = 10).expandedCommandContext(),
        )
        assertEquals(
            "spawn_terminal; timeout=0 seconds; notify_on_exit=false; max_output_tokens=42",
            SpawnTerminalArguments("pwd", name = "Check cwd", timeout = 0, notifyOnExit = false, maxOutputTokens = 42)
                .expandedCommandContext(),
        )
    }

    test("expanded command details keep long multiline input at narrow widths") {
        val command = "first\n  " + "x".repeat(290) + "\nlast"
        runMosaicTest {
            val text = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    ExpandedEvent(commandEvent(SpawnTerminalArguments(command, name = "Inspect source", timeout = 10)), 20)
                }
            }
            assertTrue(text.startsWith("v Inspect source\n"))
            assertTrue("cmd:\nfirst\n  " in text)
            assertTrue("last\noutput" in text)
            assertEquals(290, text.substringAfter("cmd:").substringBefore("\noutput").count { it == 'x' })
            assertFalse("..." in text)
            assertFalse("Command:" in text)
        }
    }

    test("runningTerminalOutputHasNoSyntheticExitCodeAndPreservesEmptyOutput") {
        val event = StableSpawnTerminal(
            callId = "spawn-bg",
            arguments = SpawnTerminalArguments(cmd = "tail -f build.log", name = "Follow build log", timeout = 0),
            result = StableSpawnTerminalResult.Output(
                SpawnTerminalOutput("private-chunk", 0.0, originalTokenCount = 0, output = ""),
            ),
        )
        runMosaicTest {
            val text = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { ExpandedEvent(event) }
            }
            assertTrue("v Follow build log" in text)
            assertTrue("spawn_terminal; timeout=0 seconds" in text)
            assertTrue("cmd:\ntail -f build.log" in text)
            assertTrue("output(wall_time=0.0s; original_token_count=0):" in text)
            assertFalse("exit_code" in text)
            assertFalse("private-chunk" in text)
        }
    }

    test("searchDefinitionsHaveIndependentDisclosureAndKeepNamespaceWrapper") {
        val tools = Json.decodeFromString<List<LoadableToolSpec>>(
            """[
              {"type":"namespace","name":"calendar","description":"namespace-description","tools":[
                {"type":"function","name":"create","description":"create-description","strict":true,
                 "defer_loading":true,"parameters":{"type":"object","properties":{}}},
                {"type":"function","name":"delete","description":"delete-description",
                 "parameters":{"type":"object","properties":{}}}
              ]},
              {"type":"function","name":"independent","description":"other-description",
               "parameters":{"type":"object","properties":{}}}
            ]""",
        )
        val arguments = Json.parseToJsonElement("""{"query":"calendar","limit":4}""")
        val event = StableServerToolSearch(
            ResponseItem.ServerToolSearchCall(arguments = arguments),
            ResponseItem.ServerToolSearchOutput(status = "completed", tools = tools),
        )
        runMosaicTest {
            val text = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { ExpandedEvent(event) }
            }
            assertTrue(text.startsWith("v Search available tools\nserver_tool_search; query=\"calendar\"; limit=4"))
            assertTrue("> calendar.create" in text)
            assertTrue("> calendar.delete" in text)
            assertTrue("> independent" in text)
            assertFalse("namespace-description" in text)
            sendMouseEvent(MouseEvent(0, 2, MouseEvent.Type.Press, MouseEvent.Button.Left))
            awaitSnapshot()
            sendMouseEvent(MouseEvent(0, 2, MouseEvent.Type.Release, MouseEvent.Button.Left))
            val expanded = kotlinx.coroutines.withTimeout(5_000) {
                var snapshot = awaitSnapshot()
                while ("namespace-description" !in snapshot) snapshot = awaitSnapshot()
                snapshot
            }
            assertTrue("\"type\": \"namespace\"" in expanded)
            assertTrue("\"strict\": true" in expanded)
            assertTrue("\"defer_loading\": true" in expanded)
            assertTrue("delete-description" in expanded)
            assertTrue("> independent" in expanded)
            assertFalse("other-description" in expanded)
        }
    }

    test("hostedSearchRetainsArbitraryArgumentsAndHasNoEmptyResultGroup") {
        val arguments = Json.parseToJsonElement("""{"query":"custom","limit":0,"nested":{"flag":false}}""")
        val event = StableServerToolSearch(
            ResponseItem.ServerToolSearchCall(arguments = arguments),
            ResponseItem.ServerToolSearchOutput(status = "completed", tools = emptyList()),
        )
        runMosaicTest {
            val text = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { ExpandedEvent(event, 120) }
            }
            assertTrue("""query="custom"; limit=0; nested={"flag":false}""" in text)
            assertTrue(text.startsWith("v Search available tools\nserver_tool_search; "))
            assertFalse("Arguments" in text)
            assertFalse("Result" in text)
        }
    }

    test("utilityRendersOriginalTextWithoutArgumentOrResultGroups") {
        listOf("clock" to "curr_time", null to "get_context_remaining").forEach { (namespace, name) ->
            val event = StableFallbackJsonTool(
                "utility",
                name = name,
                namespace = namespace,
                arguments = JsonObject(emptyMap()),
                result = JsonPrimitive("The original returned sentence."),
                success = true,
            )
            runMosaicTest {
                val text = setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { ExpandedEvent(event) }
                }
                assertTrue("The original returned sentence." in text)
                assertFalse("Arguments" in text)
                assertFalse("Result" in text)
                assertFalse("{}" in text)
                assertFalse("Tool:" in text)
            }
        }
    }

    test("readMediaKeepsFullPathAndOnlyShowsChangedOutputDetail") {
        val event = StableReadMedia(
            "media",
            arguments = ReadMediaToolArguments(
                "/images/" + "z".repeat(270) + ".png",
                MediaDetail.Original,
            ),
            result = StableReadMediaResult.Success(
                ReadMediaToolOutput("data:image/png;base64,SECRET", MediaDetail.High),
            ),
        )
        runMosaicTest {
            val text = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { ExpandedEvent(event, 30) }
            }
            assertEquals(270, text.substringBefore("read_media").count { it == 'z' })
            assertTrue("read_media; detail=original" in text)
            assertTrue("output_detail: high" in text)
            assertFalse("SECRET" in text)
            assertFalse("path:" in text)
            val defaultText = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    ExpandedEvent(event.copy(arguments = ReadMediaToolArguments("/image.png")))
                }
            }
            assertFalse("output_detail" in defaultText)
            assertFalse("detail=" in defaultText)
        }
    }

    test("readMediaFailureStaysFlatAndPreservesItsRecordedMessage") {
        val event = StableReadMedia(
            "media",
            arguments = ReadMediaToolArguments("/missing.png"),
            result = StableReadMediaResult.Failure("read media failed"),
        )
        runMosaicTest {
            val text = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { ExpandedEvent(event) }
            }
            assertTrue("error: read media failed" in text)
            assertFalse("> Result" in text)
        }
    }

    test("hostedImageShowsOnlyExplicitReferenceFormatsWithoutPlaceholder") {
        val event = StableImageGenerationCall(
            ResponseItem.ImageGenerationCall(
                status = "completed",
                revisedPrompt = "revised",
                result = "https://example.test/a.png",
            ),
        )
        runMosaicTest {
            val text = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { ExpandedEvent(event) }
            }
            assertTrue("v Generate image\nhosted_image_generation" in text)
            assertTrue("revised_prompt: revised" in text)
            assertTrue("result: https://example.test/a.png" in text)
            assertFalse("[generated" in text)
            val encoded = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    ExpandedEvent(event.copy(item = event.item.copy(result = "ENCODED_PAYLOAD")))
                }
            }
            assertFalse("ENCODED_PAYLOAD" in encoded)
            assertFalse("result:" in encoded)
        }
    }

    test("await uses the same title when pending, completed, and failed") {
        val arguments = AwaitEventArguments(message = "等待作业完成", timeoutSeconds = 3)
        val pending = PendingAwait("await", arguments = arguments, timeoutAt = Instant.fromEpochMilliseconds(3000))
        runMosaicTest {
            val text = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(100)) { pending.render() }
                }
            }
            assertEquals("> ${arguments.displayMessage}", text)
            val opened = clickHistoryLine(text, "> ${arguments.displayMessage}", "await_event")
            assertTrue("timeout: 3 seconds" in opened, opened)
            assertTrue("deadline:" in opened, opened)
            assertFalse("Tool: await_event" in opened, opened)
            assertFalse("> Arguments" in opened, opened)
            assertFalse("events:" in opened, opened)
            for ((outcome, detail) in listOf(
                StableAwaitEventResult.Output(AwaitEventOutput(Instant.fromEpochMilliseconds(0))) to "timestamp: 1970-01-01T00:00:00Z",
                StableAwaitEventResult.Failure("fixture wait failed") to "error: fixture wait failed",
            )) {
                val event = StableAwait("await", arguments = arguments, result = outcome)
                val expanded = setContentAndSnapshot {
                    io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { ExpandedEvent(event) }
                }
                assertEquals("v ${arguments.displayMessage}", expanded.lineSequence().first())
                assertTrue("timeout: 3 seconds" in expanded, expanded)
                assertTrue(detail in expanded, expanded)
                assertFalse("events:" in expanded, expanded)
            }
            val legacy = StableAwait(
                "historical",
                arguments = AwaitEventArguments(events = listOf(AwaitEventInput.TerminalExited(7)), name = "Historical wait"),
                result = StableAwaitEventResult.Output(AwaitEventOutput(Instant.fromEpochSeconds(0))),
            )
            val history = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { ExpandedEvent(legacy) }
            }
            assertTrue("v Historical wait" in history && "events: Terminal legacy session 7 exits" in history, history)
        }
    }

    test("pending and recorded spawn_terminal show the same intent and terminal reference") {
        val terminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        val arguments = SpawnTerminalArguments("printf ok", "Check output", timeout = 10, notifyOnExit = false)
        val deadline = Instant.fromEpochSeconds(110)
        val pending = PendingSpawnTerminalAwait(
            "spawn", arguments = arguments, terminalId = terminal,
            startedAt = Instant.fromEpochSeconds(100), timeoutAt = deadline,
        )
        val committed = StableSpawnTerminal(
            pending.callId,
            arguments = arguments,
            result = StableSpawnTerminalResult.Output(
                SpawnTerminalOutput("chunk", 0.1, 0, 1, "ok", terminal, TerminalExecutionStatus.Exited),
            ),
        )
        runMosaicTest {
            val collapsed = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    Box(Modifier.width(100)) { pending.render() }
                }
            }
            assertEquals("> Check output", collapsed)
            val running = clickHistoryLine(collapsed, "> Check output", "spawn_terminal; timeout=10 seconds; notify_on_exit=false")
            assertTrue("cmd:\nprintf ok" in running, running)
            assertTrue("terminal_id: ${terminal.value}" in running, running)
            assertTrue("deadline:" in running, running)
            assertFalse("Tool: spawn_terminal" in running, running)
            assertFalse("> Process" in running, running)
            assertFalse("> Deadline" in running, running)
            val recorded = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { ExpandedEvent(committed) }
            }
            assertTrue(recorded.startsWith("v Check output\nspawn_terminal; timeout=10 seconds; notify_on_exit=false"), recorded)
            assertFalse("Tool: spawn_terminal" in recorded, recorded)
            assertTrue("cmd:\nprintf ok" in recorded, recorded)
            assertTrue("terminal_id=${terminal.value}; exit_code=0" in recorded, recorded)
            assertFalse("status=exited" in recorded, recorded)
        }
    }

    test("server tool search renders failed and incomplete status lines") {
        val failedEvent = StableServerToolSearch(
            ResponseItem.ServerToolSearchCall(arguments = Json.parseToJsonElement("""{"query":"tools"}""")),
            ResponseItem.ServerToolSearchOutput(status = "failed", tools = emptyList()),
        )
        val incompleteEvent = StableServerToolSearch(
            ResponseItem.ServerToolSearchCall(arguments = Json.parseToJsonElement("""{"query":"tools"}""")),
            ResponseItem.ServerToolSearchOutput(status = "incomplete", tools = emptyList()),
        )
        runMosaicTest {
            val failedText = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { ExpandedEvent(failedEvent) }
            }
            assertTrue("status: failed" in failedText, failedText)
            val incompleteText = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { ExpandedEvent(incompleteEvent) }
            }
            assertTrue("status: incomplete" in incompleteText, incompleteText)
        }
    }

    test("invalidInternalInputIsNotReparsedButExternalFallbackIsPreserved") {
        val original = "{\"cmd\":\nBROKEN"
        val event = StableInvalidToolCall(
            "bad",
            invocation = InvalidToolInvocation.Function(name = "exec_command", arguments = original),
            message = "invalid syntax",
        )
        runMosaicTest {
            val text = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { ExpandedEvent(event) }
            }
            assertTrue("exec_command\narguments: $original\nerror: invalid syntax" in text)
            assertFalse("> Invocation" in text)
            val spawn = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    ExpandedEvent(event.copy(invocation = InvalidToolInvocation.Function("spawn_terminal", arguments = original)))
                }
            }
            assertTrue("v Run a command\nspawn_terminal\narguments: $original\nerror: invalid syntax" in spawn, spawn)
            assertFalse("> Invocation" in spawn)
            val await = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    ExpandedEvent(event.copy(invocation = InvalidToolInvocation.Function("await_event", arguments = original)))
                }
            }
            assertTrue("v Wait for events\nawait_event\narguments: $original\nerror: invalid syntax" in await)
            val external = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers {
                    ExpandedEvent(
                        event.copy(
                            invocation = InvalidToolInvocation.Function(
                                name = "external",
                                arguments = original,
                            ),
                        ),
                    )
                }
            }
            assertTrue("> Invocation" in external)
            assertTrue("> Error" in external)
            assertFalse("BROKEN" in external)
        }
    }

    test("hostedWebUsesAllQueriesAndNeverInventsAnOutput") {
        val event = StableWebSearchCall(
            ResponseItem.WebSearchCall(
                action = WebSearchAction.Search("first", listOf("second", "third")),
            ),
        )
        runMosaicTest {
            val text = setContentAndSnapshot {
                io.github.stream29.kodex.app.ui.WithMosaicComponentRenderers { ExpandedEvent(event) }
            }
            assertTrue("v Search first\nSearch second\nSearch third\nhosted_web_search" in text)
            assertFalse("output" in text)
            assertFalse("Arguments" in text)
        }
    }
}

@Composable
private fun ExpandedEvent(event: AgentCommit, width: Int = 100) {
    Box(Modifier.width(width)) {
        event.render(HistoryExpansionBinding({ true }, {}), null)
    }
}

private fun commandEvent(arguments: SpawnTerminalArguments): StableSpawnTerminal =
    StableSpawnTerminal(
        "command",
        arguments = arguments,
        result = StableSpawnTerminalResult.Output(
            SpawnTerminalOutput("chunk-secret", 0.0, 0, 0, "[output truncated]"),
        ),
    )

private suspend fun TestMosaic<String>.clickHistoryLine(screen: String, label: String, expected: String): String {
    val row = screen.lines().indexOfFirst { it.trimEnd() == label }
    check(row >= 0) { "Missing '$label' in:\n$screen" }
    sendMouseEvent(MouseEvent(1, row, MouseEvent.Type.Press, MouseEvent.Button.Left))
    sendMouseEvent(MouseEvent(1, row, MouseEvent.Type.Release))
    return withTimeout(5_000) {
        var snapshot: String
        do { snapshot = awaitSnapshot() } while (expected !in snapshot)
        snapshot
    }
}
