package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
val terminalOutputReaderTest by testSuite {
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
