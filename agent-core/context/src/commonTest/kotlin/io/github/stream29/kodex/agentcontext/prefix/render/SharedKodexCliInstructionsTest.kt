package io.github.stream29.kodex.agentcontext.prefix.render

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val sharedKodexCliInstructionsTest by testSuite {
    test("shared CLI instructions advertise --file and agent sql --query without --stdin") {
        val text = renderSharedKodexCliInstructions()
        assertFalse("--stdin" in text)
        assertTrue("--file [<env>:]<path>" in text)
        assertTrue("/dev/fd" in text)
        assertTrue("kodex agent sql (--schema | --query <SQL> | --file [<env>:]<path>)" in text)
        assertTrue("kodex agent spawn [--root] [--name NAME] [--message TEXT | --file PATH]" in text)
        assertTrue("kodex agent throw (--message TEXT | --file PATH)" in text)
        assertTrue("kodex agent commit (--message TEXT | -m TEXT) [--todo JSON | --file PATH] [--agent ID]" in text)
        assertTrue("use `[]` to clear it" in text)
        assertTrue("`--file` reads only the todo array" in text)
        assertTrue("kodex <server> <tool> [--json <JSON> | --file <path>]" in text)
        assertTrue("The Backend reads reference images from the Daemon and saves the returned image on the target Daemon environment." in text)
        assertFalse("The CLI uploads those local files" in text)
    }
}
