package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AcpLlmProviderWatermarkTest {
    @Test
    fun legacyV8FirstAttachPreSendFailureInvalidatesWithUnknownWatermarkAndRebuildsWithHistoryInstruction() = runTest {
        val host = TestHost(acpSettings())
        // Simulate v8 prefix: initial user message persisted, first attach wrote cursor with null watermark, then failed pre-send.
        host.accept(user("First task before v8 crash"))
        host.seedContinuation("ext-v8-first", lastDispatchedCommitIndex = null)

        val wire = ProviderWire(createdSessionId = "ext-v9-fresh")
        withProvider(host, { wire }) { provider ->
            val running = async { request(provider, host, host.accept()) }
            val prompt = wire.prompts.receive()
            assertEquals("ext-v9-fresh", prompt.sid)
            assertEquals(listOf("initialize", "session/new", "session/prompt"), wire.methods)
            assertEquals(renderAcpHistoryReadInstruction(AgentId(1)), prompt.texts.first())
            assertEquals(AcpRecoveryContinuationPrompt, prompt.texts.last())
            wire.answer(prompt, "Recovered cleanly")
            assertEquals(RequestFinish.Finish, running.await())

            val invalidations = host.history().filterIsInstance<StableContinuationInvalid>()
            assertEquals(listOf(StableContinuationInvalid("legacy_watermark_unknown")), invalidations)
            val active = host.storage.activeAcpContinuation(host.settings(), host.currentFrontier())
            assertEquals("ext-v9-fresh", active?.externalSessionId)
            assertNotNull(active?.lastDispatchedCommitIndex)
        }
    }

    @Test
    fun legacyV8OldCompactCursorInvalidatesWithUnknownWatermarkAndRebuildsWithHistoryInstruction() = runTest {
        val host = TestHost(acpSettings())
        // Simulate v8 prefix: old /compact wrote summary + continuation with null watermark.
        host.accept(user("Prior work"))
        host.storage.commit(listOf(assistant("Done")))
        host.storage.commit(
            listOf(
                StableSummaryCompaction("Prior summary", listOf(user("Prior work"))),
                StableContinuation(
                    ContinuationCursor.Acp("acp", host.settings().cwd, "ext-v8-compact", lastDispatchedCommitIndex = null),
                    host.storage.cacheNonce(),
                ),
            ),
        )

        val wire = ProviderWire(createdSessionId = "ext-v9-post-compact")
        withProvider(host, { wire }) { provider ->
            val running = async { request(provider, host, host.accept(user("Continue after compact"))) }
            val prompt = wire.prompts.receive()
            assertEquals("ext-v9-post-compact", prompt.sid)
            assertEquals(listOf("initialize", "session/new", "session/prompt"), wire.methods)
            assertEquals(listOf(renderAcpHistoryReadInstruction(AgentId(1)), "Continue after compact"), prompt.texts)
            wire.answer(prompt, "Resumed")
            assertEquals(RequestFinish.Finish, running.await())

            assertEquals(
                listOf(StableContinuationInvalid("legacy_watermark_unknown")),
                host.history().filterIsInstance<StableContinuationInvalid>(),
            )
            val active = host.storage.activeAcpContinuation(host.settings(), host.currentFrontier())
            assertEquals("ext-v9-post-compact", active?.externalSessionId)
            assertNotNull(active?.lastDispatchedCommitIndex)
        }
    }

    @Test
    fun notAttemptedTransportFailureBeforeSendLineRollsBackCreatedSessionWithoutFlushRace() = runTest {
        val host = TestHost(acpSettings())
        val firstWire = ProviderWire(createdSessionId = "ext-dead-before-send")
        val secondWire = ProviderWire(createdSessionId = "ext-rebuilt")
        val wires = ArrayDeque(listOf(firstWire, secondWire))
        var dropped = false
        host.afterAppend = { commits, _ ->
            if (!dropped && commits.any { it is StableContinuation }) {
                dropped = true
                // Kill transport AFTER PG wrote continuation and BEFORE AcpV1Bridge.send enters sendLine.
                firstWire.exit(IOException("transport died before sendLine"))
                runCurrent()
            }
        }
        withProvider(host, wires::removeFirst) { provider ->
            val failure = assertFailsWith<RecoverableTurnInterruptionException> {
                request(provider, host, host.accept(user("Never touched wire")))
            }
            assertIs<AcpPromptNotAttemptedException>(failure.cause)
            assertTrue(firstWire.prompts.tryReceive().isFailure, "Zero bytes may be sent on wire")
            assertNull(host.externalId(), "Created session must be invalidated on NotAttempted rollback")
            assertEquals(
                listOf(StableContinuationInvalid("prompt_not_attempted")),
                host.history().filterIsInstance<StableContinuationInvalid>(),
            )

            // Next Resume sees no active continuation and rebuilds cleanly with historyInstruction.
            val running = async { request(provider, host, host.accept()) }
            val rebuiltPrompt = secondWire.prompts.receive()
            assertEquals("ext-rebuilt", rebuiltPrompt.sid)
            assertEquals(renderAcpHistoryReadInstruction(AgentId(1)), rebuiltPrompt.texts.first())
            secondWire.answer(rebuiltPrompt, "Recovered")
            assertEquals(RequestFinish.Finish, running.await())
        }
    }

    @Test
    fun notAttemptedTransportFailureBeforeSendLineRollsBackReusedWatermarkSoResumeDeliversMissedInput() = runTest {
        val host = seededHost("ext-live", lastDispatchedCommitIndex = 0)
        val firstWire = ProviderWire()
        val secondWire = ProviderWire()
        val wires = ArrayDeque(listOf(firstWire, secondWire))
        var dropped = false
        host.afterAppend = { commits, _ ->
            if (!dropped && commits.any { it is StableContinuation }) {
                dropped = true
                firstWire.exit(IOException("transport died before sendLine"))
                runCurrent()
            }
        }
        withProvider(host, wires::removeFirst) { provider ->
            val failure = assertFailsWith<RecoverableTurnInterruptionException> {
                request(provider, host, host.accept(user("Must not be lost")))
            }
            assertIs<AcpPromptNotAttemptedException>(failure.cause)
            assertTrue(firstWire.prompts.tryReceive().isFailure)
            val activeAfterRollback = host.storage.activeAcpContinuation(host.settings(), host.currentFrontier())
            assertEquals("ext-live", activeAfterRollback?.externalSessionId)
            assertEquals(0, activeAfterRollback?.lastDispatchedCommitIndex, "Watermark must roll back to previous value")

            // Next Resume catches up the unsent user message from (0 + 1 .. frontier] and delivers it.
            val running = async { request(provider, host, host.accept()) }
            val caughtUp = secondWire.prompts.receive()
            assertEquals("ext-live", caughtUp.sid)
            assertEquals(listOf("Must not be lost"), caughtUp.texts)
            secondWire.answer(caughtUp, "Delivered on retry")
            assertEquals(RequestFinish.Finish, running.await())
        }
    }

    @Test
    fun notAttemptedStopCancellationAfterPgCommitInPublishHeadRollsBackBothCreatedAndReused() = runTest {
        // 1) Created session cancelled right after PG commit (simulating publishHead() cancellation).
        run {
            val host = TestHost(acpSettings())
            val wire = ProviderWire(createdSessionId = "ext-stop-created")
            host.afterAppend = { commits, _ ->
                if (commits.any { it is StableContinuation }) {
                    host.active = false
                    throw CancellationException("TurnStopRequested during publishHead")
                }
            }
            withProvider(host, { wire }) { provider ->
                assertFailsWith<CancellationException> {
                    request(provider, host, host.accept(user("Stopped after commit")))
                }
                assertTrue(wire.prompts.tryReceive().isFailure)
                assertNull(host.externalId())
                assertEquals(
                    listOf(StableContinuationInvalid("prompt_not_attempted")),
                    host.history().filterIsInstance<StableContinuationInvalid>(),
                )
            }
        }

        // 2) Reused session cancelled right after PG commit (simulating publishHead() cancellation).
        run {
            val host = seededHost("ext-live", lastDispatchedCommitIndex = 0)
            val wire = ProviderWire()
            host.afterAppend = { commits, _ ->
                if (commits.any { it is StableContinuation }) {
                    host.active = false
                    throw CancellationException("TurnStopRequested during publishHead")
                }
            }
            withProvider(host, { wire }) { provider ->
                assertFailsWith<CancellationException> {
                    request(provider, host, host.accept(user("Stopped after watermark advance")))
                }
                assertTrue(wire.prompts.tryReceive().isFailure)
                val active = host.storage.activeAcpContinuation(host.settings(), host.currentFrontier())
                assertEquals("ext-live", active?.externalSessionId)
                assertEquals(0, active?.lastDispatchedCommitIndex)
            }
        }
    }

    @Test
    fun possiblySentFailureAfterSendLineEnteredRetainsNextWatermarkConservativelyWithoutReplay() = runTest {
        val host = seededHost("ext-live", lastDispatchedCommitIndex = 0)
        val failingWire = ProviderWire(failPromptSendLine = { IOException("broken pipe mid-write") })
        val resumeWire = ProviderWire()
        val wires = ArrayDeque(listOf(failingWire, resumeWire))
        withProvider(host, wires::removeFirst) { provider ->
            val turn = host.accept(user("Possibly sent input"))
            val inputCommitIndex = host.currentFrontier().mainTrackIndex
            assertFailsWith<RecoverableTurnInterruptionException> {
                request(provider, host, turn)
            }
            val active = host.storage.activeAcpContinuation(host.settings(), host.currentFrontier())
            assertEquals("ext-live", active?.externalSessionId)
            assertEquals(inputCommitIndex, active?.lastDispatchedCommitIndex, "PossiblySent must retain nextWatermark")

            // Next Resume sends only the recovery continuation prompt, NOT replaying the possibly-sent input.
            val running = async { request(provider, host, host.accept()) }
            val next = resumeWire.prompts.receive()
            assertEquals("ext-live", next.sid)
            assertEquals(listOf(AcpRecoveryContinuationPrompt), next.texts)
            resumeWire.answer(next, "Continued without replay")
            assertEquals(RequestFinish.Finish, running.await())
        }
    }

    @Test
    fun externalMissingUsesHistoryInstructionOnlyWithoutReplayingOlderInboundEventsInline() = runTest {
        val host = seededHost("ext-missing", lastDispatchedCommitIndex = 0)
        // Persist an earlier missed objective event after watermark 0.
        host.storage.commit(listOf(StableTerminalExitedEvent(sessionId = 7, name = "build", command = "make", exitCode = 0)))
        val missingWire = ProviderWire(resumeMissing = true)
        val freshWire = ProviderWire(createdSessionId = "ext-rebuilt")
        val wires = ArrayDeque(listOf(missingWire, freshWire))
        withProvider(host, wires::removeFirst) { provider ->
            val running = async { request(provider, host, host.accept(user("Current message"))) }
            val prompt = freshWire.prompts.receive()
            assertEquals("ext-rebuilt", prompt.sid)
            assertEquals(listOf(renderAcpHistoryReadInstruction(AgentId(1)), "Current message"), prompt.texts)
            assertTrue(prompt.texts.none { "make" in it }, "ExternalMissing must not replay old inbound events inline")
            freshWire.answer(prompt, "Rebuilt")
            assertEquals(RequestFinish.Finish, running.await())
        }
    }

    @Test
    fun liveReuseCatchesUpInboundSteerTypesInOrderExcludesAssistantMessagesAndFixesEarlyExit() = runTest {
        val host = seededHost("ext-live", lastDispatchedCommitIndex = 0)
        val termEvent = StableTerminalExitedEvent(sessionId = 7, name = "build", command = "make", exitCode = 0)
        val childEvent = StableSubagentCompletedEvent(AgentId(9))
        val schedEvent = StableScheduleEvent(11L, "nightly check")
        val askEvent = StableAskUserEvent(
            AskId(1),
            testAskQuestion,
            RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes")))),
        )
        val cursorAtZero = StableContinuation(
            ContinuationCursor.Acp("acp", host.settings().cwd, "ext-live", lastDispatchedCommitIndex = 0),
            host.storage.cacheNonce(),
        )
        host.storage.commit(listOf(termEvent))
        host.storage.commit(listOf(StableError("previous offline failure")))
        // Production finishPrompt commits silent/non-silent assistant messages alongside the preserved watermark cursor.
        host.storage.commit(listOf(StableAssistantMessage(emptyList(), phase = MessagePhase.FinalAnswer), cursorAtZero))
        host.storage.commit(listOf(assistant("Prior assistant reply that must not be replayed"), cursorAtZero))
        host.storage.commit(listOf(childEvent))
        host.storage.commit(listOf(schedEvent))
        host.storage.commit(listOf(askEvent))

        val wire = ProviderWire()
        withProvider(host, { wire }) { provider ->
            // Unrenderable direct input (empty text) MUST NOT skip early while catch-up debt exists!
            val turn = host.accept(user(""))
            val running = async { request(provider, host, turn) }
            val prompt = wire.prompts.receive()
            assertEquals("ext-live", prompt.sid)
            val expectedParts = formatSteerAsPromptParts(listOf(termEvent, childEvent, schedEvent, askEvent))
                .filterIsInstance<AcpPromptPart.Text>()
                .map { it.text }
            assertEquals(expectedParts, prompt.texts)
            assertTrue(prompt.texts.none { "Prior assistant reply" in it })
            assertTrue(prompt.texts.none { "previous offline failure" in it })
            wire.answer(prompt, "Handled all missed events")
            assertEquals(RequestFinish.Finish, running.await())

            val active = host.storage.activeAcpContinuation(host.settings(), host.currentFrontier())
            assertEquals("ext-live", active?.externalSessionId)
            assertTrue(assertNotNull(active?.lastDispatchedCommitIndex) >= turn.beforeInputsIndex)
        }
    }

    @Test
    fun nativeCompactPreservesNonNullWatermarkWithoutSkippingUnreadInboundEvents() = runTest {
        val host = seededHost("ext-live", lastDispatchedCommitIndex = 0)
        val unread = StableScheduleEvent(42L, "arrived before compact")
        host.storage.commit(listOf(unread))
        val wire = ProviderWire(advertiseCompact = true, onPrompt = { prompt ->
            if (prompt.texts == listOf("/compact")) {
                complete(prompt, "end_turn")
            } else {
                answer(prompt, "Handled unread schedule")
            }
        })
        withProvider(host, { wire }) { provider ->
            compact(provider, host)
            val afterCompact = host.storage.activeAcpContinuation(host.settings(), host.currentFrontier())
            assertEquals("ext-live", afterCompact?.externalSessionId)
            assertEquals(0, afterCompact?.lastDispatchedCommitIndex, "/compact must preserve previous watermark")
            assertEquals(listOf("/compact"), wire.prompts.receive().texts)

            val running = async { request(provider, host, host.accept(user("After compact"))) }
            val next = wire.prompts.receive()
            val expected = formatSteerAsPromptParts(listOf(unread, user("After compact")))
                .filterIsInstance<AcpPromptPart.Text>()
                .map { it.text }
            assertEquals(expected, next.texts)
            assertEquals(RequestFinish.Finish, running.await())
        }
    }
}
