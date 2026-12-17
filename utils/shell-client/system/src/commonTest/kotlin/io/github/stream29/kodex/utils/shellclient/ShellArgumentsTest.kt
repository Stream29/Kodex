package io.github.stream29.kodex.utils.shellclient

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

val shellArgumentsTest by testSuite {
    test("shared shell command arguments distinguish login and non-login invocations") {
        for (type in listOf(ShellType.Sh, ShellType.Bash, ShellType.Zsh)) {
            assertEquals(listOf("-c"), type.argumentsBeforeCommand(login = false))
            assertEquals(listOf("-lc"), type.argumentsBeforeCommand(login = true))
        }
        assertEquals(listOf("-NoLogo", "-NoProfile", "-Command"), ShellType.PowerShell.argumentsBeforeCommand(login = false))
        assertEquals(listOf("-Command"), ShellType.PowerShell.argumentsBeforeCommand(login = true))
        for (login in listOf(false, true)) {
            assertEquals(listOf("/d", "/s", "/c"), ShellType.Cmd.argumentsBeforeCommand(login))
        }
    }
}
