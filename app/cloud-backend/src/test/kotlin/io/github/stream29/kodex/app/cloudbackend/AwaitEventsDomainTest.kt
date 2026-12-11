package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.AwaitAgentPhase
import io.github.stream29.kodex.rpc.models.AwaitEventsResult
import io.github.stream29.kodex.rpc.models.AwaitTriggeredEvent
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.seconds

private val clock = object : Clock {
    override fun now(): Instant = Instant.parse("2026-12-06T12:00:00Z")
}
private val terminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
private val examples = linkedMapOf<CliAwaitEventInput, AwaitTriggeredEvent>(
    CliAwaitEventInput.TerminalExited(terminal) to AwaitTriggeredEvent.TerminalExited(terminal, EnvironmentTerminalStatus.Exited, 7),
    CliAwaitEventInput.AgentStopped(42, 9) to AwaitTriggeredEvent.AgentStopped(42, AwaitAgentPhase.AssistantMessage, 9),
    CliAwaitEventInput.AskUserAnswered(42, 1) to AwaitTriggeredEvent.AskUserAnswered(
        42, 1, RequestUserInputResponse(mapOf("choice" to RequestUserInputAnswer(listOf("yes")))),
    ),
)

private class TestAwaitSources(ready: Boolean = false) {
    private class Target(val state: MutableStateFlow<AwaitTriggeredEvent?>) {
        val subscribed = CompletableDeferred<Unit>()
    }

    private val targets = examples.mapValues { (_, result) -> Target(MutableStateFlow(result.takeIf { ready })) }
    val readers = AtomicInteger()
    val coordinator = AwaitEventsCoordinator(::observe, clock)

    suspend fun observe(input: CliAwaitEventInput): AwaitEventObservation {
        val target = targets[input] ?: rejectBusiness(when (input) {
            is CliAwaitEventInput.TerminalExited -> BusinessErrorCode.SHELL_NOT_REGISTERED
            is CliAwaitEventInput.AgentStopped -> BusinessErrorCode.AGENT_NOT_FOUND
            is CliAwaitEventInput.AskUserAnswered -> BusinessErrorCode.ASK_NOT_FOUND
            is CliAwaitEventInput.Timeout -> error("Unexpected timeout source")
        })
        return AwaitEventObservation(
            target.state.value,
            target.state.onSubscription {
                readers.incrementAndGet()
                target.subscribed.complete(Unit)
            }.filterNotNull().onCompletion { readers.decrementAndGet() },
        )
    }

    fun fire(input: CliAwaitEventInput) {
        targets.getValue(input).state.value = examples.getValue(input)
    }

    suspend fun waitForReaders(inputs: Set<CliAwaitEventInput> = targets.keys) {
        for (input in inputs) targets.getValue(input).subscribed.await()
    }
}

val awaitEventsCoordinatorTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("one snapshot contains all four events already satisfied, with no subscriptions") {
        val sources = TestAwaitSources(ready = true)
        val result = sources.coordinator.open(AwaitEventsRequest(examples.keys.toList())).single()
        assertEquals(AwaitEventsResult(examples.values.toList(), false, clock.now()), result)
        assertEquals(0, sources.readers.get())
    }

    test("each event source wakes a pending wait and subscriptions close") {
        for ((input, value) in examples) {
            val sources = TestAwaitSources()
            withTimeout(5.seconds) {
                val outcome = async { sources.coordinator.open(AwaitEventsRequest(listOf(input))).single() }
                sources.waitForReaders(setOf(input))
                sources.fire(input)
                assertEquals(AwaitEventsResult(listOf(value), false, clock.now()), outcome.await())
                assertEquals(0, sources.readers.get())
            }
        }
    }

    test("a change before subscription is observed, and an ANY winner cancels the other readers") {
        val input = examples.keys.last()
        val request = AwaitEventsRequest(examples.keys.toList() + CliAwaitEventInput.Timeout(30_000))
        val between = TestAwaitSources()
        val flow = between.coordinator.open(request)
        between.fire(input)
        withTimeout(5.seconds) {
            assertEquals(listOf(examples.getValue(input)), flow.single().triggered)
            assertEquals(0, between.readers.get())
            val competing = TestAwaitSources()
            val result = async { competing.coordinator.open(request).single() }
            competing.waitForReaders()
            competing.fire(input)
            assertEquals(listOf(examples.getValue(input)), result.await().triggered)
            assertEquals(0, competing.readers.get())
        }
    }

    test("shortest timeout wins and releases all subscriptions") {
        val sources = TestAwaitSources()
        val request = AwaitEventsRequest(examples.keys.toList() +
            listOf(CliAwaitEventInput.Timeout(30_000), CliAwaitEventInput.Timeout(80)))
        withTimeout(5.seconds) {
            val result = sources.coordinator.open(request).single()
            assertEquals(AwaitEventsResult(emptyList(), true, clock.now()), result)
            assertEquals(0, sources.readers.get())
        }
    }

    test("unknown targets fail before a ready event is returned") {
        val sources = TestAwaitSources(ready = true)
        for ((input, code) in listOf(
            CliAwaitEventInput.TerminalExited(EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAQ")) to BusinessErrorCode.SHELL_NOT_REGISTERED,
            CliAwaitEventInput.AgentStopped(999) to BusinessErrorCode.AGENT_NOT_FOUND,
            CliAwaitEventInput.AskUserAnswered(42, 999) to BusinessErrorCode.ASK_NOT_FOUND,
        )) {
            assertEquals(code, assertFailsWith<BusinessRejected> {
                sources.coordinator.open(AwaitEventsRequest(listOf(examples.keys.first(), input)))
            }.code)
        }
        assertEquals(0, sources.readers.get())
    }
}
