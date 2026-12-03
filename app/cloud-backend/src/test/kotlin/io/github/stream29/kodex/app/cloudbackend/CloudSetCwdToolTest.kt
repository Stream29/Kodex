package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val cloudSetCwdToolTest by testSuite {
    test("scan degradation is limited to daemon connectivity failures") {
        assertTrue(RemoteCallState.FailedNotDispatched(NotDispatchedReason.EnvironmentOffline, "").canDegradeContextScan())
        assertTrue(RemoteCallState.FailedDisconnectedUnknownOutcome(
            ConnectionGeneration(1), DisconnectReason.SocketClosed, "",
        ).canDegradeContextScan())
        assertFalse(RemoteCallState.FailedNotDispatched(NotDispatchedReason.ConcurrencyLimitReached, "").canDegradeContextScan())
        assertFalse(RemoteCallState.FailedToolError("Invalid context root", null).canDegradeContextScan())
        assertFalse(RemoteCallState.FailedToolError("Scan exceeds the 2 MiB cap", null).canDegradeContextScan())
    }

    test("directory resolution leaves absolute and home paths to the target daemon") {
        fun resolve(path: String) = resolveRemoteQueryPath(DirectoryQuery(path, "/current"), OsPlatform.Linux, false)
        assertEquals("/current/../next", resolve("../next"))
        assertEquals("/other", resolve("/other"))
        assertEquals("~", resolve("~"))
        assertEquals("~/projects", resolve("~/projects"))
    }

    test("cross-environment paths must be absolute or home-relative on the target OS") {
        fun resolve(path: String, platform: OsPlatform) =
            resolveRemoteQueryPath(DirectoryQuery(path, "/old"), platform, true)
        assertNull(resolve("child", OsPlatform.Linux))
        assertNull(resolve("C:\\new", OsPlatform.Linux))
        assertNull(resolve("/linux/new", OsPlatform.Windows))
        assertNull(resolve("C:new", OsPlatform.Windows))
        assertEquals("C:\\new", resolve("C:\\new", OsPlatform.Windows))
        assertEquals("\\\\server\\share", resolve("\\\\server\\share", OsPlatform.Windows))
        assertEquals("~\\new", resolve("~\\new", OsPlatform.Windows))
        assertEquals("/new", resolve("/new", OsPlatform.Linux))
    }
}
