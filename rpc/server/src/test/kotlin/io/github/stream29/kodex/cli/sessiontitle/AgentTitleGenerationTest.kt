package io.github.stream29.kodex.cli.sessiontitle

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.rpc.server.FixtureAgentSettings
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val agentTitleGenerationTest by testSuite(compartment = { TestCompartment.RealTime }) {
    testFixture {
        testSuiteCoroutineScope.supervisorChildScope()
    } closeWith {
        cancelAndJoin()
    } asContextForEach {
        test("image-only and blank text leave eligibility for the first accepted nonblank text") {
            val fixture = TitleSessionFixture()
            val captured = CompletableDeferred<String>()
            val job = CompletableDeferred<Job>()
            var calls = 0
            val generator = SessionTitleGenerator { text, model, effort ->
                calls++
                captured.complete(text)
                job.complete(currentCoroutineContext().job)
                assertEquals(OpenAiModelId("configured-title-model"), model)
                assertEquals(ReasoningEffort.High, effort)
                SessionTitleGenerationResult.Generated("Name accepted user text")
            }
            var currentSettings = SessionTitleSettings(enabled = true)
            fixture.attach(this, settings = { currentSettings }, generator = generator)
            for (content in listOf(
                listOf(ContentItem.InputText(" \n ")),
                listOf(ContentItem.InputImage("data:image/png;base64,AA==")),
            )) {
                fixture.appendUserMessage(content)
                yield()
            }
            assertEquals(0, calls)
            currentSettings = SessionTitleSettings(
                enabled = true,
                model = OpenAiModelId("configured-title-model"),
                reasoningEffort = ReasoningEffort.High,
            )
            val content = listOf(
                ContentItem.InputText(" "),
                ContentItem.InputImage("data:image/png;base64,AA=="),
                ContentItem.InputText("Use the first nonblank text"),
                ContentItem.InputText("Not a combined prompt"),
            )
            fixture.appendUserMessage(content)
            assertEquals("Use the first nonblank text", withTimeout(5.seconds) { captured.await() })
            job.await().join()
            withTimeout(5.seconds) {
                while (fixture.latestSettings().name != "Name accepted user text") {
                    delay(10)
                }
            }
            fixture.appendUserMessage(listOf(ContentItem.InputText("Second message")))
            yield()
            assertEquals(1, calls)
        }

        test("disabled and nondefault names consume the first accepted text without requesting a title") {
            for (customName in listOf(false, true)) {
                val fixture = TitleSessionFixture(initialName = if (customName) "Chosen initial name" else "Session 1")
                var titleSettings = SessionTitleSettings(enabled = customName)
                val generator = SessionTitleGenerator { _, _, _ -> error("This gate must not call the provider") }
                fixture.attach(this, settings = { titleSettings }, generator = generator)
                fixture.appendUserMessage(listOf(ContentItem.InputText("Accepted first text")))
                yield()
                titleSettings = SessionTitleSettings(enabled = true)
                val current = fixture.latestSettings()
                assertTrue(fixture.compareAndSetSettings(current, current.copy(name = "Session 99")))
                fixture.appendUserMessage(listOf(ContentItem.InputText("Second text after re-enable")))
                yield()
                assertEquals("Session 99", fixture.latestSettings().name)
            }
        }

        test("rejected and throwing title requests leave the accepted message intact and do not retry") {
            for (throws in listOf(false, true)) {
                val fixture = TitleSessionFixture()
                val job = CompletableDeferred<Job>()
                var calls = 0
                val generator = SessionTitleGenerator { _, _, _ ->
                    calls++
                    job.complete(currentCoroutineContext().job)
                    if (throws) error("Synthetic optional generation failure")
                    SessionTitleGenerationResult.Rejected("No usable title")
                }
                fixture.attach(this, settings = { SessionTitleSettings(enabled = true) }, generator = generator)
                val accepted = fixture.appendUserMessage(
                    listOf(ContentItem.InputText("Persist before optional title generation")),
                )
                withTimeout(5.seconds) { job.await() }.join()
                assertEquals(accepted, fixture.storage.currentHead().headIndex)
                assertTrue(fixture.storage.getSettingsAt(accepted).name.startsWith("Session "))
                fixture.appendUserMessage(listOf(ContentItem.InputText("Do not retry")))
                yield()
                assertEquals(1, calls)
            }
        }

        test("persists one generated title through storage CAS including pending steer submission") {
            val fixture = TitleSessionFixture()
            val capturedRequest = CompletableDeferred<Triple<String, OpenAiModelId, ReasoningEffort>>()
            fixture.attach(
                this,
                settings = { SessionTitleSettings(enabled = true, model = null, reasoningEffort = ReasoningEffort.Low) },
                generator = SessionTitleGenerator { text, model, reasoningEffort ->
                    capturedRequest.complete(Triple(text, model, reasoningEffort))
                    SessionTitleGenerationResult.Generated("Plan agent title handoff")
                },
            )
            fixture.pendingSteer.value = listOf(StableUserMessage(listOf(ContentItem.InputText("Plan the agent title handoff."))))
            assertEquals(
                Triple("Plan the agent title handoff.", OpenAiModelId("gpt-6-luna"), ReasoningEffort.Low),
                withTimeout(5.seconds) { capturedRequest.await() },
            )
            val titleIndex = withTimeout(5.seconds) {
                fixture.headFlow.first { head ->
                    fixture.storage.getSettingsAt(head.headIndex).name == "Plan agent title handoff"
                }.headIndex
            }
            assertEquals("Plan agent title handoff", fixture.storage.getSettingsAt(titleIndex).name)
        }

        test("an ACP session never starts local title generation for its first message") {
            val fixture = TitleSessionFixture()
            val initial = fixture.latestSettings()
            val runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("test-client"))
            fixture.replaceSettings(initial.copy(runner = runner))
            val gateReached = CompletableDeferred<Unit>()
            val generation = CompletableDeferred<Unit>()
            fixture.attach(
                this,
                settings = { SessionTitleSettings(enabled = true) },
                manuallyRenamed = { gateReached.complete(Unit); false },
                generator = SessionTitleGenerator { _, _, _ ->
                    generation.complete(Unit)
                    SessionTitleGenerationResult.Generated("Unexpected local title")
                },
            )
            fixture.appendUserMessage(listOf(ContentItem.InputText("Name the session remotely.")))
            withTimeout(5.seconds) { gateReached.await() }
            assertNull(withTimeoutOrNull(200.milliseconds) { generation.await() })
            assertEquals(initial.name, fixture.latestSettings().name)
        }

        test("switching from Responses to ACP discards an in-flight local title") {
            val fixture = TitleSessionFixture()
            val initial = fixture.latestSettings()
            val generation = CompletableDeferred<Job>()
            val release = CompletableDeferred<Unit>()
            fixture.attach(
                this,
                settings = { SessionTitleSettings(enabled = true) },
                generator = SessionTitleGenerator { _, _, _ ->
                    generation.complete(currentCoroutineContext().job)
                    release.await()
                    SessionTitleGenerationResult.Generated("Unexpected late title")
                },
            )
            fixture.appendUserMessage(listOf(ContentItem.InputText("Start on Responses.")))
            val job = withTimeout(5.seconds) { generation.await() }
            val current = fixture.latestSettings()
            fixture.replaceSettings(current.copy(runner = AgentRunnerSettings.fresh(AgentProviderConfig.Acp("test-client"))))
            release.complete(Unit)
            withTimeout(5.seconds) { job.join() }
            assertEquals(initial.name, fixture.latestSettings().name)
        }

        test("an explicit Agent rename wins over an in-flight generated title") {
            val fixture = TitleSessionFixture()
            val generationStarted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val job = CompletableDeferred<Job>()
            fixture.attach(
                this,
                settings = {
                    SessionTitleSettings(
                        enabled = true,
                        model = OpenAiModelId("title-model"),
                        reasoningEffort = ReasoningEffort.High,
                    )
                },
                generator = SessionTitleGenerator { _, _, _ ->
                    job.complete(currentCoroutineContext().job)
                    generationStarted.complete(Unit)
                    release.await()
                    SessionTitleGenerationResult.Generated("Late automatic title")
                },
            )
            fixture.appendUserMessage(listOf(ContentItem.InputText("Keep this explicit title.")))
            withTimeout(5.seconds) { generationStarted.await() }
            val renamedAt = fixture.replaceSettings(fixture.latestSettings().copy(name = "Manual title"))
            release.complete(Unit)
            job.await().join()
            assertEquals("Manual title", fixture.storage.getSettingsAt(renamedAt).name)
            assertEquals("Manual title", fixture.latestSettings().name)
        }

        test("history replacement restores eligibility when no accepted text remains") {
            val fixture = TitleSessionFixture()
            var calls = 0
            val firstAttempt = CompletableDeferred<Unit>()
            val secondAttempt = CompletableDeferred<Unit>()
            fixture.attach(
                this,
                settings = { SessionTitleSettings(enabled = true) },
                generator = SessionTitleGenerator { _, _, _ ->
                    val callNumber = ++calls
                    if (callNumber == 1) {
                        firstAttempt.complete(Unit)
                        SessionTitleGenerationResult.Rejected("Keep default title for revert")
                    } else {
                        secondAttempt.complete(Unit)
                        SessionTitleGenerationResult.Generated("Replacement title")
                    }
                },
            )
            fixture.appendUserMessage(listOf(ContentItem.InputText("Generate a replacement title.")))
            withTimeout(5.seconds) { firstAttempt.await() }
            assertEquals(1, calls)

            fixture.revertTo(0)

            fixture.appendUserMessage(listOf(ContentItem.InputText("Second try after revert.")))
            withTimeout(5.seconds) { secondAttempt.await() }
            withTimeout(5.seconds) {
                fixture.headFlow.first { head ->
                    fixture.storage.getSettingsAt(head.headIndex).name == "Replacement title"
                }
            }
            assertEquals(2, calls)
        }

        test("history replacement remains consumed when accepted text is retained") {
            val fixture = TitleSessionFixture()
            var calls = 0
            val firstAttempt = CompletableDeferred<Unit>()
            fixture.attach(
                this,
                settings = { SessionTitleSettings(enabled = true) },
                generator = SessionTitleGenerator { _, _, _ ->
                    val callNumber = ++calls
                    if (callNumber == 1) {
                        firstAttempt.complete(Unit)
                        SessionTitleGenerationResult.Rejected("Keep default title while consuming first text")
                    } else {
                        SessionTitleGenerationResult.Generated("Unexpected title")
                    }
                },
            )
            fixture.appendUserMessage(listOf(ContentItem.InputText("Keep the existing title attempt.")))
            withTimeout(5.seconds) { firstAttempt.await() }
            fixture.appendUserMessage(listOf(ContentItem.InputText("Discard only the second message.")))
            yield()

            fixture.revertTo(1)
            fixture.appendUserMessage(listOf(ContentItem.InputText("Third message after partial revert.")))
            delay(50)
            assertEquals(1, calls)
        }
    }
}

private class TitleSessionFixture(
    initialName: String = "Session 1",
) {
    val storage = InMemoryKodexAgentStorage(FixtureAgentSettings.copy(name = initialName), AgentId(1))
    val pendingSteer = MutableStateFlow<List<AgentCommit.Steerable>>(emptyList())
    val headFlow = combine(storage.cacheNonce, storage.latestIndexFlow) { nonce, index ->
        TimelineHead(RevertClock(nonce), index)
    }.distinctUntilChanged()

    suspend fun latestSettings(): KodexAgentSettings = storage.getSettingsAt(storage.currentHead().headIndex)

    suspend fun appendUserMessage(content: List<ContentItem>): Int {
        val frontier = storage.currentMainTrackFrontier()
        return storage.commitIfAt(
            frontier.revertClock,
            frontier.turnClock,
            frontier.mainTrackIndex,
            listOf(StableUserMessage(content)),
        )
    }

    suspend fun replaceSettings(settings: KodexAgentSettings): Int {
        val frontier = storage.currentMainTrackFrontier()
        return storage.commitIfAt(
            frontier.revertClock,
            frontier.turnClock,
            frontier.mainTrackIndex,
            listOf(settings),
        )
    }

    suspend fun compareAndSetSettings(expect: KodexAgentSettings, update: KodexAgentSettings): Boolean {
        val frontier = storage.currentMainTrackFrontier()
        return try {
            val current = storage.getLastCommitsIn(
                0..frontier.mainTrackIndex,
                AgentCommitType.SettingsTypes,
                limit = 1,
                expectedRevertClock = frontier.revertClock,
            ).lastOrNull()?.commit
            if (current != expect) return false
            if (expect != update) {
                storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(update))
            }
            true
        } catch (_: MainTrackFrontierMismatchException) {
            false
        } catch (_: RevertClockMismatchException) {
            false
        }
    }

    suspend fun revertTo(commitIndex: Int): TimelineHead {
        val frontier = storage.currentMainTrackFrontier()
        return storage.revertTo(frontier.revertClock, frontier.turnClock, commitIndex)
    }

    fun attach(
        scope: CoroutineScope,
        settings: () -> SessionTitleSettings,
        generator: SessionTitleGenerator,
        manuallyRenamed: suspend () -> Boolean = { false },
    ): Job = attachSessionTitleGeneration(
        scope = scope,
        storage = storage,
        headFlow = headFlow,
        pendingSteerFlow = pendingSteer,
        compareAndSetSettings = ::compareAndSetSettings,
        settings = settings,
        generator = generator,
        manuallyRenamed = manuallyRenamed,
    )
}
