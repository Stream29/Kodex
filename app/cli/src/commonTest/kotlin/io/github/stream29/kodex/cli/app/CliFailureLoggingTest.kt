package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.oshai.kotlinlogging.DirectLoggerFactory
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.github.oshai.kotlinlogging.Level
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.processId
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame

val cliFailureLoggingTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("thin CLI selects the direct logger before disabling console logging") {
        val previousFactory = KotlinLoggingConfiguration.loggerFactory
        val previousStartup = KotlinLoggingConfiguration.logStartupMessage
        val previousLevel = if (previousFactory === DirectLoggerFactory) {
            KotlinLoggingConfiguration.direct.logLevel
        } else null
        try {
            initializeCliLogging()
            assertSame(DirectLoggerFactory, KotlinLoggingConfiguration.loggerFactory)
            assertFalse(KotlinLoggingConfiguration.logStartupMessage)
            assertEquals(Level.OFF, KotlinLoggingConfiguration.direct.logLevel)
        } finally {
            if (previousLevel != null) KotlinLoggingConfiguration.direct.logLevel = previousLevel
            KotlinLoggingConfiguration.loggerFactory = previousFactory
            KotlinLoggingConfiguration.logStartupMessage = previousStartup
        }
    }

    test("early errors do not create fresh Home directories and write diagnostics only into existing Homes") {
        val home = Path(SystemTemporaryDirectory, "cli-failure-logging-${Random.nextLong()}")
        val fixtureCredential = "opaque-fixture-credential"
        val failure = CliCredentialFailure(
            "outer failure marker",
            IllegalArgumentException("cause marker: $fixtureCredential"),
            fixtureCredential,
        )
        val fs = SystemCoroutineFileSystem
        val previousLevel = KotlinLoggingConfiguration.direct.logLevel
        try {
            KotlinLoggingConfiguration.direct.logLevel = Level.OFF
            val messages = mutableListOf<String>()
            val result = runCliSafely({ logCliFailure(it, home) }, messages::add) { throw failure }
            assertEquals(1, result)
            assertContains(messages.single(), "Unable to run Kodex: outer failure marker")
            assertContains(messages.single(), "Caused by: IllegalArgumentException: cause marker")
            assertFalse(fixtureCredential in messages.single())
            val stderr = mutableListOf<String>()
            createCliCoroutineExceptionHandler(home = { home }, stderrOutput = stderr::add)
                .handleException(kotlin.coroutines.EmptyCoroutineContext, failure)
            assertContains(stderr.single(), "Unhandled CLI coroutine failure: outer failure marker")
            assertContains(stderr.single(), "Caused by: IllegalArgumentException: cause marker")
            assertFalse(fixtureCredential in stderr.single())
            assertFalse(fs.exists(home))

            fs.createDirectories(home, mustCreate = true)
            logCliFailure(failure, home)
            val failureLog = fs.list(Path(home, "log"))
                .single { it.name.matches(Regex("Cli-${processId()}-[0-9]+\\.log")) }
            val diagnostic = fs.readString(failureLog)
            assertContains(diagnostic, "outer failure marker")
            assertContains(diagnostic, "cause marker")
            assertFalse(fixtureCredential in diagnostic)
        } finally {
            KotlinLoggingConfiguration.direct.logLevel = previousLevel
            suspend fun removeTree(path: Path) {
                val meta = fs.metadataOrNull(path) ?: return
                if (meta.isDirectory) fs.list(path).forEach { removeTree(it) }
                fs.delete(path, mustExist = false)
            }
            removeTree(home)
        }
    }
}
