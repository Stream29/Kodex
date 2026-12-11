package io.github.stream29.kodex.tool.unifiedexec

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.default

val unifiedExecRealStdoutBufferPosixPropertyTest by testSuite(
    compartment = { TestCompartment.RealTime },
) {
    registerReal1MiBStdoutBufferProperties(shell = Shell.default)
}
