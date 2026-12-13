package io.github.stream29.kodex.app.application.contract

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.agent.contract.AgentTerminal
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.utils.rpcexception.SessionNotActive
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
val terminalOutputReaderTest by testSuite {
    for ((terminal, completion) in listOf(
        TerminalLifecycle.Exited(7) to TerminalOutputPhase.Complete(7),
        TerminalLifecycle.Killed to TerminalOutputPhase.Killed,
    )) {
        test("one G67 subscription waits without polling and drains $terminal tail") { runTest {
            val release = CompletableDeferred<Unit>()
            val fixture = TestTerminal { offset ->
                emit(TerminalLifecycle.Running to chunk(offset, "ready\n"))
                release.await()
                emit(terminal to chunk(6uL, "尾", total = 10uL))
                emit(terminal to chunk(9uL, "\n"))
                error("The drained frame must stop collection")
            }
            val reader = TerminalOutputReader(fixture)
            assertTrue(fixture.offsets.isEmpty())
            val job = launch { reader.observe() }
            runCurrent()
            assertEquals("ready\n", reader.state.value.plainText())
            advanceTimeBy(20_000L)
            assertEquals(listOf(0uL), fixture.offsets)
            fixture.lifecycle.value = terminal
            assertEquals(TerminalOutputPhase.Reading, reader.state.value.phase)
            release.complete(Unit)
            job.join()
            assertEquals(completion, reader.state.value.phase)
            assertEquals("ready\n尾\n", reader.state.value.plainText())
            assertEquals(listOf(0uL), fixture.offsets)
        } }
    }

    test("G67 reopens at the last applied byte without replay or breaking UTF-8") { runTest {
        val utf8 = "中🙂\n".encodeToByteArray()
        val fixture = TestTerminal { offset ->
            if (offset == 0uL) {
                emit(TerminalLifecycle.Running to StdoutSlice(
                    utf8.copyOfRange(0, 4), byteArrayOf(), 0uL, 0uL, 4uL, utf8.size.toULong(),
                ))
                throw BusinessCallException(BusinessCallFailure.Transient)
            }
            assertEquals(4uL, offset)
            emit(TerminalLifecycle.Exited(0) to StdoutSlice(
                utf8.copyOfRange(4, utf8.size), byteArrayOf(), 0uL, offset, utf8.size.toULong(), utf8.size.toULong(),
            ))
        }
        val reader = TerminalOutputReader(fixture)
        reader.observe()
        assertEquals(listOf(0uL, 4uL), fixture.offsets)
        assertEquals("中🙂\n", reader.state.value.plainText())
        assertEquals(TerminalOutputPhase.Complete(0), reader.state.value.phase)
    } }

    test("G67 preserves the exact omission between large retained head and tail") { runTest {
        val head = "head\n" + "h".repeat(120_000)
        val tail = "尾🙂\n" + "t".repeat(120_000)
        val headBytes = head.encodeToByteArray()
        val tailBytes = tail.encodeToByteArray()
        val gap = 870_000uL
        val total = (headBytes.size + tailBytes.size).toULong() + gap
        val fixture = TestTerminal { offset ->
            assertEquals(0uL, offset)
            emit(TerminalLifecycle.Exited(0) to StdoutSlice(headBytes, tailBytes, gap, offset, total, total))
        }
        val reader = TerminalOutputReader(fixture)
        reader.observe()
        val state = reader.state.value
        val marker = state.items.filterIsInstance<TerminalOutputItem.BackendOmission>().single()
        val index = state.items.indexOf(marker)
        assertEquals(gap, marker.bytes)
        assertEquals(head, TerminalOutputState(state.items.take(index), state.phase).plainText())
        assertEquals(tail, TerminalOutputState(state.items.drop(index + 1), state.phase).plainText())
    } }

    test("typed failures, byte conservation, and cancellation stay distinct") { runTest {
        val removed = BusinessCallException(
            BusinessCallFailure.Reported(BusinessError(BusinessErrorCode.SHELL_NOT_REGISTERED, "fixture")),
        )
        for ((failure, phase) in listOf(removed to TerminalOutputPhase.Removed, SessionNotActive() to TerminalOutputPhase.SessionInactive)) {
            val reader = TerminalOutputReader(TestTerminal { throw failure })
            reader.observe()
            assertEquals(phase, reader.state.value.phase)
            assertSame(failure, reader.state.value.failure)
        }
        val invalid = TerminalOutputReader(TestTerminal { offset ->
            emit(TerminalLifecycle.Running to chunk(offset, "safe"))
            emit(TerminalLifecycle.Exited(0) to chunk(4uL, "duplicate").copy(omittedByteCount = 1uL))
        })
        invalid.observe()
        assertEquals(TerminalOutputPhase.ReadFailed, invalid.state.value.phase)
        assertContains(assertNotNull(invalid.state.value.failure?.message), "Invalid terminal output byte counts")
        assertEquals("safe", invalid.state.value.plainText())
        val cancelled = TerminalOutputReader(TestTerminal { awaitCancellation() })
        val job = launch { cancelled.observe() }
        runCurrent()
        job.cancelAndJoin()
        assertEquals(TerminalOutputPhase.Reading, cancelled.state.value.phase)
    } }

    test("the open line keeps its key and prior snapshots; dense and wide output stay bounded") {
        val window = TerminalOutputWindow()
        window.append('a'.code)
        val first = assertNotNull(window.takeSnapshot())
        window.append('b'.code)
        val next = assertNotNull(window.takeSnapshot())
        assertEquals(first.single().id, next.single().id)
        assertEquals("a", assertIs<TerminalOutputItem.Text>(first.single()).text)
        assertEquals("ab", assertIs<TerminalOutputItem.Text>(next.single()).text)
        assertNull(window.takeSnapshot())
        repeat(70_000) { window.append('\n'.code) }
        val dense = assertNotNull(window.takeSnapshot())
        assertEquals(4_096, dense.size)
        assertEquals(70_000L - 4_095, assertIs<TerminalOutputItem.WindowEviction>(dense.first()).items)
        repeat(400_000) { window.append(0x1f642) }
        val long = assertNotNull(window.takeSnapshot())
        val pieces = long.filterIsInstance<TerminalOutputItem.Text>()
        assertTrue(pieces.sumOf { it.text.length * 2 } <= 1_048_576)
        assertTrue(pieces.all { it.text.length <= 4_096 && !it.text.first().isLowSurrogate() })
        assertEquals(long.size, long.map { it.id }.distinct().size)
    }
}

private class TestTerminal(private val frames: suspend FlowCollector<Pair<TerminalLifecycle, StdoutSlice>>.(ULong) -> Unit) : AgentTerminal {
    override val id = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
    override val environmentId = "test"
    override val environmentName = "Test"
    override val name = "fixture"
    override val command = "fixture"
    override val cwd = "/work"
    override val shell: String? = null
    override val createdAt = Instant.DISTANT_PAST
    override val hardDeadlineAt: Instant? = null
    override val lifecycle = MutableStateFlow<TerminalLifecycle>(TerminalLifecycle.Running)
    val offsets = mutableListOf<ULong>()
    override fun followOutput(offset: ULong) = flow {
        offsets += offset
        val downstream = this
        frames(FlowCollector { (lifecycle, slice) -> downstream.emit(EnvironmentTerminalOutputFrame(id, lifecycle, slice)) }, offset)
    }
    override fun kill(): Unit = error("The output reader must not kill terminals")
}

private fun chunk(offset: ULong, text: String, total: ULong? = null): StdoutSlice {
    val bytes = text.encodeToByteArray()
    val end = offset + bytes.size.toULong()
    return StdoutSlice(bytes, byteArrayOf(), 0uL, offset, end, total ?: end)
}

private fun TerminalOutputState.plainText(): String = buildString {
    items.filterIsInstance<TerminalOutputItem.Text>().forEach {
        append(it.text)
        if (it.endsLine) append('\n')
    }
}
