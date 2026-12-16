package io.github.stream29.kodex.tool.applypatch

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.applypatch.Patch
import kotlinx.coroutines.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val applyPatchFailureBoundaryTest by testSuite {
    test("unexpected working-directory failure propagates to runtime caller") {
        val client = ApplyPatchToolClient(workingDirectoryProvider = {
            error("private directory error")
        })
        val patch = Patch("*** Begin Patch\n*** End Patch", emptyList())
        val failure = assertFailsWith<IllegalStateException> { client.apply(patch) }
        assertEquals("private directory error", failure.message)
    }

    test("cancellation from the patch client propagates") {
        val cancellation = CancellationException("cancel")
        val client = ApplyPatchToolClient(workingDirectoryProvider = { throw cancellation })
        val patch = Patch("*** Begin Patch\n*** End Patch", emptyList())
        assertEquals(cancellation, assertFailsWith<CancellationException> { client.apply(patch) })
    }
}
