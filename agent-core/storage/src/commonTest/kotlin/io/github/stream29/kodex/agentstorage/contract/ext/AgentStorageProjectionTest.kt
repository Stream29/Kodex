package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResume
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val agentStorageProjectionTest by testSuite {
    test("the active window excludes non-conversation commits sharing dialogue indexes") {
        val storage = InMemoryKodexAgentStorage.empty()
        val stamp = Instant.parse("2026-11-18T00:00:00Z")
        val prior = StableUserMessage(listOf(ContentItem.InputText("before checkpoint")))
        val after = StableUserMessage(listOf(ContentItem.InputText("after checkpoint")))
        val point = StableContextCompaction(encryptedContent = "fixture", retainedItems = listOf(prior))
        val settings = KodexAgentSettings(
            cwd = AgentCwd("test-env", "."),
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("fixture"))),
        )
        storage.appendFixture(listOf(prior, settings), stamp)
        storage.appendFixture(listOf(point, StableResume(), settings, LlmRequestMeta.Response(totalTokens = 5L, elapsedNanoseconds = 1_000_000L, outputTokens = 0)), stamp)
        val end = storage.appendFixture(
            listOf(after, UnstableSnapshot(emptyList()), AskUserSnapshot(emptyList())),
            stamp,
        )
        assertEquals(listOf<AgentCommit>(point, StableResume(), after), storage.activeMessageWindowAt(end))
    }

    test("latestActiveContinuation enforces compaction window, invalid sentinel, revertClock, and tail model output") {
        val storage = InMemoryKodexAgentStorage.empty()
        val stamp = Instant.parse("2026-11-18T00:00:00Z")
        val settings = KodexAgentSettings(
            cwd = AgentCwd("env-1", "/repo"),
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("acp-1")),
        )
        val clock1 = storage.cacheNonce()
        val cont1 = StableContinuation(
            cursor = ContinuationCursor.Acp("acp-1", AgentCwd("env-1", "/repo"), "ext-1"),
            revertClock = clock1,
        )
        val idx0 = storage.appendFixture(listOf(settings, cont1), stamp)
        assertEquals(cont1, storage.latestActiveContinuation(clock1, idx0))

        // Non-model commits and user input do not invalidate the continuation.
        val idx1 = storage.appendFixture(
            listOf(
                StableUserMessage(listOf(ContentItem.InputText("next"))),
                UnstableSnapshot(emptyList()),
                AskUserSnapshot(emptyList()),
                LlmRequestMeta.Usage(10L),
            ),
            stamp,
        )
        assertEquals(cont1, storage.latestActiveContinuation(clock1, idx1))

        // RevertClock mismatch invalidates the continuation.
        assertNull(storage.latestActiveContinuation(clock1 + 1L, idx1))

        // Subsequent model output invalidates the continuation.
        val idx2 = storage.appendFixture(
            listOf(StableAssistantMessage(listOf(ContentItem.OutputText("reply")), phase = MessagePhase.FinalAnswer)),
            stamp,
        )
        assertNull(storage.latestActiveContinuation(clock1, idx2))

        // New continuation at tail restores validity; ContinuationInvalid supersedes it.
        val cont2 = StableContinuation(
            cursor = ContinuationCursor.Acp("acp-1", AgentCwd("env-1", "/repo"), "ext-2"),
            revertClock = clock1,
        )
        val idx3 = storage.appendFixture(listOf(cont2), stamp)
        assertEquals(cont2, storage.latestActiveContinuation(clock1, idx3))

        val idx4 = storage.appendFixture(listOf(settings, StableContinuationInvalid("switch_llm")), stamp)
        assertNull(storage.latestActiveContinuation(clock1, idx4))

        // Compaction checkpoint with same-index continuation preserves it; without continuation clears it.
        val idx5 = storage.appendCompaction(
            expected = storage.beginTurn().second,
            output = StableSummaryCompaction("compact"),
            timestamp = stamp,
            nextWindowId = "w2",
            previousSettings = settings,
            continuation = cont2,
        )
        assertEquals(cont2, storage.latestActiveContinuation(clock1, idx5))

        val idx6 = storage.appendCompaction(
            expected = storage.beginTurn().second,
            output = StableSummaryCompaction("compact2"),
            timestamp = stamp,
            nextWindowId = "w3",
            previousSettings = settings,
        )
        assertNull(storage.latestActiveContinuation(clock1, idx6))
    }

    test("activeAcpContinuationWithIndex returns index and watermark and enforces ACP runner binding") {
        val storage = InMemoryKodexAgentStorage.empty()
        val stamp = Instant.parse("2026-11-18T00:00:00Z")
        val cwd = AgentCwd("env-1", "/repo")
        val acpSettings = KodexAgentSettings(
            cwd = cwd,
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("acp-1")),
        )
        val responsesSettings = KodexAgentSettings(
            cwd = cwd,
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses("p-1", OpenAiModelId("fixture"))),
        )
        val otherClientSettings = KodexAgentSettings(
            cwd = cwd,
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("acp-2")),
        )
        val otherCwdSettings = KodexAgentSettings(
            cwd = AgentCwd("env-1", "/other"),
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("acp-1")),
        )
        val clock = storage.cacheNonce()
        val cursor = ContinuationCursor.Acp("acp-1", cwd, "ext-1", lastDispatchedCommitIndex = 1)
        val cont = StableContinuation(cursor = cursor, revertClock = clock)
        val idx0 = storage.appendFixture(listOf(acpSettings), stamp)
        val idx1 = storage.appendFixture(listOf(StableUserMessage(listOf(ContentItem.InputText("hi"))), cont), stamp)
        val frontier = storage.currentMainTrackFrontier()

        assertEquals(0, idx0)
        assertEquals(IndexedContinuation(idx1, cursor, clock), storage.latestActiveContinuationWithIndex(clock, idx1))
        assertEquals(IndexedContinuation(idx1, cursor, clock), storage.activeAcpContinuationWithIndex(acpSettings, frontier))
        assertNull(storage.activeAcpContinuationWithIndex(responsesSettings, frontier))
        assertNull(storage.activeAcpContinuationWithIndex(otherClientSettings, frontier))
        assertNull(storage.activeAcpContinuationWithIndex(otherCwdSettings, frontier))
    }

    test("computeAcpColdStartPlan folds valid prompt_not_attempted pairs and rejects each broken condition") {
        val stamp = Instant.parse("2026-11-18T00:00:00Z")
        val cwd = AgentCwd("env-1", "/repo")
        val acpSettings = KodexAgentSettings(
            cwd = cwd,
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("acp-1")),
        )
        fun userMsg(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))
        fun acpCont(sid: String, w: Int?, clock: Long) = StableContinuation(
            cursor = ContinuationCursor.Acp("acp-1", cwd, sid, lastDispatchedCommitIndex = w),
            revertClock = clock,
        )

        // Two consecutive valid (Created, prompt_not_attempted) pairs fold completely so prior inbound stays direct.
        val folded = InMemoryKodexAgentStorage.empty()
        val clock = folded.cacheNonce()
        folded.appendFixture(listOf(acpSettings), stamp) // 0
        val u1 = folded.appendFixture(listOf(userMsg("first")), stamp) // 1
        folded.appendFixture(listOf(acpCont("ext-failed-1", u1, clock)), stamp) // 2
        folded.appendFixture(listOf(StableContinuationInvalid("prompt_not_attempted")), stamp) // 3
        val u2 = folded.appendFixture(listOf(userMsg("second")), stamp) // 4
        folded.appendFixture(listOf(acpCont("ext-failed-2", u2, clock)), stamp) // 5
        folded.appendFixture(listOf(StableContinuationInvalid("prompt_not_attempted")), stamp) // 6
        val planFolded = folded.computeAcpColdStartPlan(folded.currentMainTrackFrontier())
        assertEquals(1..6, planFolded.directRange)
        assertEquals(0, planFolded.historyUpperBound)
        assertTrue(planFolded.warnings.isEmpty())

        // Broken condition: externalSessionId already appeared earlier in the same epoch -> not a fresh Created, cannot fold.
        val reusedSid = InMemoryKodexAgentStorage.empty()
        val c2 = reusedSid.cacheNonce()
        reusedSid.appendFixture(listOf(acpSettings), stamp) // 0
        reusedSid.appendFixture(listOf(userMsg("old")), stamp) // 1
        reusedSid.appendFixture(listOf(acpCont("ext-reused", 1, c2)), stamp) // 2
        reusedSid.appendFixture(listOf(StableAssistantMessage(listOf(ContentItem.OutputText("ok")), phase = MessagePhase.FinalAnswer)), stamp) // 3
        val u3 = reusedSid.appendFixture(listOf(userMsg("after")), stamp) // 4
        reusedSid.appendFixture(listOf(acpCont("ext-reused", u3, c2)), stamp) // 5
        val invIdx = reusedSid.appendFixture(listOf(StableContinuationInvalid("prompt_not_attempted")), stamp) // 6
        val planReused = reusedSid.computeAcpColdStartPlan(reusedSid.currentMainTrackFrontier())
        assertEquals(IntRange.EMPTY, planReused.directRange)
        assertEquals(invIdx, planReused.historyUpperBound)
        assertTrue(planReused.warnings.any { "already existed earlier" in it })

        // Broken condition: unpaired prompt_not_attempted with no preceding Created.
        val unpaired = InMemoryKodexAgentStorage.empty()
        unpaired.appendFixture(listOf(acpSettings), stamp) // 0
        unpaired.appendFixture(listOf(userMsg("hello")), stamp) // 1
        val badInv = unpaired.appendFixture(listOf(StableContinuationInvalid("prompt_not_attempted")), stamp) // 2
        val planUnpaired = unpaired.computeAcpColdStartPlan(unpaired.currentMainTrackFrontier())
        assertEquals(IntRange.EMPTY, planUnpaired.directRange)
        assertEquals(badInv, planUnpaired.historyUpperBound)
        assertTrue(planUnpaired.warnings.any { "Unpaired prompt_not_attempted" in it })

        // Broken condition: stale revertClock on preceding Created prevents folding.
        val stalePrev = InMemoryKodexAgentStorage.empty()
        val c3 = stalePrev.cacheNonce()
        stalePrev.appendFixture(listOf(acpSettings), stamp) // 0
        val uStale = stalePrev.appendFixture(listOf(userMsg("stale")), stamp) // 1
        stalePrev.appendFixture(listOf(acpCont("ext-stale", uStale, c3)), stamp) // 2
        val (_, turn3) = stalePrev.beginTurn()
        val revertedHead = stalePrev.revertTo(turn3.revertClock, turn3.turnClock, 2)
        val invStale = stalePrev.appendFixture(listOf(StableContinuationInvalid("prompt_not_attempted")), stamp) // 3
        assertEquals(RevertClock(c3 + 1L), revertedHead.revertClock)
        val planStale = stalePrev.computeAcpColdStartPlan(stalePrev.currentMainTrackFrontier())
        assertEquals(IntRange.EMPTY, planStale.directRange)
        assertEquals(invStale, planStale.historyUpperBound)
        assertTrue(planStale.warnings.isNotEmpty())
    }

    test("computeAcpColdStartPlan handles management invalidations, cancel_unfenced, unknown reasons, and out-of-range watermarks") {
        val stamp = Instant.parse("2026-11-18T00:00:00Z")
        val cwd = AgentCwd("env-1", "/repo")
        val acpSettings = KodexAgentSettings(
            cwd = cwd,
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("acp-1")),
        )
        fun userMsg(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))
        fun acpCont(sid: String, w: Int?, clock: Long) = StableContinuation(
            cursor = ContinuationCursor.Acp("acp-1", cwd, sid, lastDispatchedCommitIndex = w),
            revertClock = clock,
        )

        // external_session_missing skips to underlying watermark w=1 so unsent inbound at 3 stays direct while 0..2 stays history.
        val extMissing = InMemoryKodexAgentStorage.empty()
        val c1 = extMissing.cacheNonce()
        extMissing.appendFixture(listOf(acpSettings), stamp) // 0
        extMissing.appendFixture(listOf(userMsg("sent")), stamp) // 1
        extMissing.appendFixture(listOf(acpCont("ext-1", 1, c1)), stamp) // 2
        val unsent = extMissing.appendFixture(
            listOf(StableTerminalExitedEvent(1, name = "build", command = "build", exitCode = 0)),
            stamp,
        ) // 3
        extMissing.appendFixture(listOf(StableContinuationInvalid("external_session_missing")), stamp) // 4
        val planExtMissing = extMissing.computeAcpColdStartPlan(extMissing.currentMainTrackFrontier())
        assertEquals(unsent..4, planExtMissing.directRange)
        assertEquals(unsent - 1, planExtMissing.historyUpperBound)
        assertTrue(planExtMissing.warnings.isEmpty())

        // cancel_unfenced conservatively places everything <= invalidation index into history and delivers only later inbound.
        val unfenced = InMemoryKodexAgentStorage.empty()
        val c2 = unfenced.cacheNonce()
        unfenced.appendFixture(listOf(acpSettings), stamp) // 0
        unfenced.appendFixture(listOf(userMsg("maybe sent")), stamp) // 1
        unfenced.appendFixture(listOf(acpCont("ext-2", 1, c2)), stamp) // 2
        unfenced.appendFixture(listOf(userMsg("during cancel")), stamp) // 3
        val cancelInv = unfenced.appendFixture(listOf(StableContinuationInvalid("cancel_unfenced")), stamp) // 4
        val afterCancel = unfenced.appendFixture(listOf(userMsg("after cancel")), stamp) // 5
        val planUnfenced = unfenced.computeAcpColdStartPlan(unfenced.currentMainTrackFrontier())
        assertEquals(afterCancel..afterCancel, planUnfenced.directRange)
        assertEquals(cancelInv, planUnfenced.historyUpperBound)
        assertTrue(planUnfenced.warnings.isEmpty())

        // Unknown invalidation reason and out-of-range watermark fail closed with warnings.
        val unknownReason = InMemoryKodexAgentStorage.empty()
        unknownReason.appendFixture(listOf(acpSettings), stamp) // 0
        unknownReason.appendFixture(listOf(userMsg("u1")), stamp) // 1
        val unkIdx = unknownReason.appendFixture(listOf(StableContinuationInvalid("mystery_reason")), stamp) // 2
        val planUnk = unknownReason.computeAcpColdStartPlan(unknownReason.currentMainTrackFrontier())
        assertEquals(IntRange.EMPTY, planUnk.directRange)
        assertEquals(unkIdx, planUnk.historyUpperBound)
        assertTrue(planUnk.warnings.any { "mystery_reason" in it })

        val badWatermark = InMemoryKodexAgentStorage.empty()
        val c3 = badWatermark.cacheNonce()
        badWatermark.appendFixture(listOf(acpSettings), stamp) // 0
        badWatermark.appendFixture(listOf(userMsg("u1")), stamp) // 1
        val badIdx = badWatermark.appendFixture(listOf(acpCont("ext-bad", 99, c3)), stamp) // 2
        val planBad = badWatermark.computeAcpColdStartPlan(badWatermark.currentMainTrackFrontier())
        assertEquals(IntRange.EMPTY, planBad.directRange)
        assertEquals(badIdx, planBad.historyUpperBound)
        assertTrue(planBad.warnings.any { "Out-of-range" in it })
    }

    test("computeAcpColdStartPlan handles legacy null-watermark co-grouped Final, lookback across stacked invalidations, and same-lease b narrowing") {
        val stamp = Instant.parse("2026-11-18T00:00:00Z")
        val cwd = AgentCwd("env-1", "/repo")
        val acpSettings = KodexAgentSettings(
            cwd = cwd,
            runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("acp-1")),
        )
        fun userMsg(text: String) = StableUserMessage(listOf(ContentItem.InputText(text)))
        fun acpLegacy(sid: String, clock: Long) = StableContinuation(
            cursor = ContinuationCursor.Acp("acp-1", cwd, sid, lastDispatchedCommitIndex = null),
            revertClock = clock,
        )

        // D6-升级: Legacy null-watermark co-grouped with Final at @2, then switch_llm @4, user @5, external_session_missing @6.
        // Lookback stops at m = @4 (not @6), preserving @5 as directRange while keeping 0..4 in history.
        val stacked = InMemoryKodexAgentStorage.empty()
        val c1 = stacked.cacheNonce()
        stacked.appendFixture(listOf(acpSettings), stamp) // 0
        stacked.appendFixture(listOf(userMsg("old")), stamp) // 1
        stacked.appendFixture(
            listOf(
                StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer),
                acpLegacy("legacy-1", c1),
            ),
            stamp,
        ) // 2 (eMax = 2)
        stacked.appendFixture(listOf(userMsg("ambiguous before switch")), stamp) // 3
        stacked.appendFixture(listOf(acpSettings, StableContinuationInvalid("switch_llm")), stamp) // 4
        val preserved = stacked.appendFixture(listOf(userMsg("new after switch")), stamp) // 5
        stacked.appendFixture(listOf(StableContinuationInvalid("external_session_missing")), stamp) // 6
        val planStacked = stacked.computeAcpColdStartPlan(stacked.currentMainTrackFrontier())
        assertEquals(preserved..6, planStacked.directRange)
        assertEquals(preserved - 1, planStacked.historyUpperBound)

        // Active legacy null-watermark co-grouped with Final at @2, followed by new inbound @3:
        // Without beforeInputsIndex (new worker), @3 is conservatively placed in history;
        // with same-lease beforeInputsIndex = 2, @3 is proven unsent and delivered directly.
        val activeLegacy = InMemoryKodexAgentStorage.empty()
        val c2 = activeLegacy.cacheNonce()
        activeLegacy.appendFixture(listOf(acpSettings), stamp) // 0
        activeLegacy.appendFixture(listOf(userMsg("old")), stamp) // 1
        val finalIdx = activeLegacy.appendFixture(
            listOf(
                StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer),
                acpLegacy("legacy-2", c2),
            ),
            stamp,
        ) // 2
        val freshIdx = activeLegacy.appendFixture(listOf(userMsg("fresh steer")), stamp) // 3
        val frontier2 = activeLegacy.currentMainTrackFrontier()

        val conservativePlan = activeLegacy.computeAcpColdStartPlan(frontier2, beforeInputsIndex = null)
        assertEquals(IntRange.EMPTY, conservativePlan.directRange)
        assertEquals(freshIdx, conservativePlan.historyUpperBound)

        val narrowedPlan = activeLegacy.computeAcpColdStartPlan(frontier2, beforeInputsIndex = finalIdx)
        assertEquals(freshIdx..freshIdx, narrowedPlan.directRange)
        assertEquals(finalIdx, narrowedPlan.historyUpperBound)

        // If an unfolded StableContinuation exists in (b, h], b narrowing is rejected conservatively.
        activeLegacy.appendFixture(
            listOf(
                StableContinuation(
                    cursor = ContinuationCursor.Responses("p-1", OpenAiModelId("m"), cwd, previousResponseId = "r1"),
                    revertClock = c2,
                ),
            ),
            stamp,
        ) // 4
        activeLegacy.appendFixture(listOf(StableContinuationInvalid("legacy_watermark_unknown")), stamp) // 5
        val frontierWithUnfolded = activeLegacy.currentMainTrackFrontier()
        val unnarrowed = activeLegacy.computeAcpColdStartPlan(frontierWithUnfolded, beforeInputsIndex = finalIdx)
        assertEquals(IntRange.EMPTY, unnarrowed.directRange)
        assertEquals(5, unnarrowed.historyUpperBound)

        // RevertClock mismatch propagates cleanly.
        val empty = InMemoryKodexAgentStorage.empty()
        val badFrontier = MainTrackFrontier(RevertClock(999L), empty.currentMainTrackFrontier().turnClock, -1)
        assertFailsWith<RevertClockMismatchException> {
            empty.computeAcpColdStartPlan(badFrontier)
        }
    }
}
