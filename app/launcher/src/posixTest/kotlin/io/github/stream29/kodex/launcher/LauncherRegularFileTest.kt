@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.launcher

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.io.files.Path
import platform.posix.getpid
import platform.posix.mkfifo
import platform.posix.unlink
import kotlinx.cinterop.convert
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val launcherRegularFileTest by testSuite {
    test("configuration refuses descriptors and a FIFO with no writer") {
        assertFailsWith<IllegalStateException> { launcherReadText(Path("/dev/fd/0")) }
        val pipe = "/tmp/kodex-launcher-${getpid()}.fifo"
        assertEquals(0, mkfifo(pipe, 384.convert()))
        try {
            assertFailsWith<IllegalStateException> { launcherReadText(Path(pipe)) }
        } finally {
            unlink(pipe)
        }
    }
}
