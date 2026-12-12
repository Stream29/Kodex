package io.github.stream29.kodex.tool.spawnterminal

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.default

val spawnTerminalRealStdoutBufferPosixPropertyTest by testSuite(
    compartment = { TestCompartment.RealTime },
) {
    registerReal1MiBStdoutBufferProperties(shell = Shell.default)
}
