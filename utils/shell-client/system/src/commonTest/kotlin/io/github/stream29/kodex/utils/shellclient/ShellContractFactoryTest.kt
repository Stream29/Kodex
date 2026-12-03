package io.github.stream29.kodex.utils.shellclient

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

val shellContractFactoryTest by testSuite {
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

    test("scope factory returns the real spec and owns an independent child Job") {
        val owner = Job()
        val client: ShellClient = CoroutineScope(owner).ShellClient()
        try {
            val clientJob = requireNotNull(client.coroutineContext[Job])
            assertNotSame(owner, clientJob)
            assertTrue(clientJob in owner.children.toList())
            client.close()
            clientJob.join()
            assertTrue(owner.isActive)
            assertFailsWith<ProcessException> {
                client.start(
                    ShellProcessCommand("sentinel", shell = Shell(ShellType.Sh, Path("/not-started/sh"))),
                )
            }
        } finally {
            client.close()
            owner.cancelAndJoin()
        }
    }
}
