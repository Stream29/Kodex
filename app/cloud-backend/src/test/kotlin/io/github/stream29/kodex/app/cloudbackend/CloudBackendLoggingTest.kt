package io.github.stream29.kodex.app.cloudbackend

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.OutputStreamAppender
import ch.qos.logback.core.read.ListAppender
import ch.qos.logback.core.rolling.TimeBasedFileNamingAndTriggeringPolicyBase
import ch.qos.logback.core.util.FileSize
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.parse
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.slf4j.helpers.NOPLoggerFactory
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private class IsolatedLoggingContext : AutoCloseable {
    val context: LoggerContext = LoggerContext().apply {
        name = "isolated-cloud-backend-logging-test"
        mdcAdapter = MDC.getMDCAdapter()
        start()
    }
    val root: Logger = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
    val stdoutBytes: ByteArrayOutputStream = ByteArrayOutputStream()
    val stdoutEncoder: PatternLayoutEncoder = PatternLayoutEncoder().apply {
        this.context = this@IsolatedLoggingContext.context
        pattern = CloudBackendLoggingOptions.DefaultPattern
        start()
    }
    val stdoutAppender: OutputStreamAppender<ILoggingEvent> = OutputStreamAppender<ILoggingEvent>().apply {
        this.context = this@IsolatedLoggingContext.context
        name = CloudBackendLoggingOptions.StdoutAppenderName
        encoder = stdoutEncoder
        setOutputStream(PrintStream(stdoutBytes, true, StandardCharsets.UTF_8))
        start()
    }
    val capturedEvents: ListAppender<ILoggingEvent> = ListAppender<ILoggingEvent>().apply {
        this.context = this@IsolatedLoggingContext.context
        name = "TEST_CAPTURE"
        start()
    }

    init {
        root.level = Level.INFO
        root.addAppender(stdoutAppender)
        root.addAppender(capturedEvents)
    }

    fun stdoutText(): String = stdoutBytes.toString(StandardCharsets.UTF_8)

    override fun close() {
        context.stop()
    }
}

private inline fun withTempDir(prefix: String, block: (Path) -> Unit) {
    val dir = Files.createTempDirectory(prefix)
    try {
        block(dir)
    } finally {
        dir.toFile().deleteRecursively()
    }
}

private fun readGzipText(path: Path): String =
    Files.newInputStream(path).use { input ->
        GZIPInputStream(input).use { gzip ->
            gzip.readAllBytes().toString(StandardCharsets.UTF_8)
        }
    }

private fun countFileAppenders(root: Logger): Int {
    var count = 0
    val iter = root.iteratorForAppenders()
    while (iter.hasNext()) {
        if (iter.next().name == CloudBackendLoggingOptions.FileAppenderName) count++
    }
    return count
}

val cloudBackendLoggingTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("production defaults match 50MB, 7 days, 512MB cap, UTC archive pattern, and cleanHistoryOnStart") {
        assertEquals("cloud-backend.log", CloudBackendLoggingOptions.DefaultLogFileName)
        assertEquals(50L * 1024L * 1024L, CloudBackendLoggingOptions.DefaultMaxFileSize.size)
        assertEquals(7, CloudBackendLoggingOptions.DefaultMaxHistory)
        assertEquals(512L * 1024L * 1024L, CloudBackendLoggingOptions.DefaultTotalSizeCap.size)
        assertTrue(CloudBackendLoggingOptions.DefaultCleanHistoryOnStart)
        assertEquals(".%d{yyyy-MM-dd,UTC}.%i.gz", CloudBackendLoggingOptions.ArchivePatternSuffix)

        withTempDir("kodex-log-defaults-") { dir ->
            IsolatedLoggingContext().use { env ->
                val handle = CloudBackendLogging.install(
                    env = { key -> if (key == CloudBackendLoggingOptions.LogDirEnv) dir.toString() else null },
                    loggerFactory = env.context,
                )
                try {
                    val active = assertNotNull(handle.activeFilePath)
                    val appender = assertNotNull(handle.fileAppender)
                    val policy = assertNotNull(handle.rollingPolicy)
                    assertEquals(dir.resolve("cloud-backend.log").toAbsolutePath().normalize(), active)
                    assertTrue(appender.isAppend)
                    assertTrue(appender.isStarted)
                    assertTrue(policy.isStarted)
                    assertEquals(7, policy.maxHistory)
                    assertTrue(policy.isCleanHistoryOnStart)
                    assertEquals("$active.%d{yyyy-MM-dd,UTC}.%i.gz", policy.fileNamePattern)
                    assertNotSame(env.stdoutEncoder, appender.encoder)
                    assertSame(policy, appender.rollingPolicy)
                    assertSame(policy, appender.triggeringPolicy)
                } finally {
                    handle.close()
                }
            }
        }
    }

    test("blank log configuration creates zero files and ignores KODEX_LOG_STDOUT=false") {
        withTempDir("kodex-log-empty-") { dir ->
            IsolatedLoggingContext().use { env ->
                val map = mapOf(
                    CloudBackendLoggingOptions.LogFileEnv to "   ",
                    CloudBackendLoggingOptions.LogDirEnv to "",
                    CloudBackendLoggingOptions.LogStdoutEnv to "false",
                )
                val handle = CloudBackendLogging.install(env = map::get, loggerFactory = env.context)
                assertNull(handle.activeFilePath)
                assertFalse(handle.detachedStdout)
                assertNotNull(env.root.getAppender(CloudBackendLoggingOptions.StdoutAppenderName))
                assertEquals(0, countFileAppenders(env.root))
                assertEquals(emptyList(), Files.list(dir).use { it.toList() })

                env.context.getLogger("test.empty").info("stdout-only-line")
                assertTrue("stdout-only-line" in env.stdoutText())
                handle.close()
            }
        }
    }

    test("KODEX_LOG_FILE takes precedence over KODEX_LOG_DIR and creates missing parent directories") {
        withTempDir("kodex-log-precedence-") { dir ->
            IsolatedLoggingContext().use { env ->
                val explicitFile = dir.resolve("nested/custom/backend.log")
                val ignoredDir = dir.resolve("ignored-dir")
                val map = mapOf(
                    CloudBackendLoggingOptions.LogFileEnv to explicitFile.toString(),
                    CloudBackendLoggingOptions.LogDirEnv to ignoredDir.toString(),
                )
                val handle = CloudBackendLogging.install(env = map::get, loggerFactory = env.context)
                try {
                    assertEquals(explicitFile.toAbsolutePath().normalize(), handle.activeFilePath)
                    assertTrue(Files.isRegularFile(explicitFile))
                    assertFalse(Files.exists(ignoredDir))
                } finally {
                    handle.close()
                }
            }
        }
    }

    test("default keeps dual STDOUT and file output with UTC/MDC format; KODEX_LOG_STDOUT=false writes file only and restores STDOUT on close") {
        withTempDir("kodex-log-dual-and-exclusive-") { dir ->
            // 1. Default dual output (STDOUT + file)
            IsolatedLoggingContext().use { env ->
                val map = mapOf(CloudBackendLoggingOptions.LogDirEnv to dir.toString())
                val handle = CloudBackendLogging.install(env = map::get, loggerFactory = env.context)
                val active = assertNotNull(handle.activeFilePath)
                assertFalse(handle.detachedStdout)
                assertNotNull(env.root.getAppender(CloudBackendLoggingOptions.StdoutAppenderName))

                MDC.put("requestId", "req-dual")
                try {
                    env.context.getLogger("test.dual").info("dual-output-message")
                } finally {
                    MDC.remove("requestId")
                }
                handle.close()

                val fileContent = Files.readString(active, StandardCharsets.UTF_8)
                assertTrue("dual-output-message" in fileContent)
                assertTrue("[req=req-dual]" in fileContent)
                assertTrue("Z [" in fileContent)
                assertTrue("dual-output-message" in env.stdoutText())
                assertTrue(env.context.isStarted, "Closing handle must not stop shared LoggerContext")
            }

            // 2. Explicit KODEX_LOG_STDOUT=false detaches STDOUT, writes exclusively to file, and restores STDOUT on close
            IsolatedLoggingContext().use { env ->
                val exclusiveFile = dir.resolve("exclusive.log")
                val map = mapOf(
                    CloudBackendLoggingOptions.LogFileEnv to exclusiveFile.toString(),
                    CloudBackendLoggingOptions.LogStdoutEnv to "false",
                )
                val handle = CloudBackendLogging.install(env = map::get, loggerFactory = env.context)
                assertTrue(handle.detachedStdout)
                assertNull(env.root.getAppender(CloudBackendLoggingOptions.StdoutAppenderName))
                assertNotNull(env.root.getAppender(CloudBackendLoggingOptions.FileAppenderName))

                env.context.getLogger("test.exclusive").info("file-only-message")
                assertFalse("file-only-message" in env.stdoutText())
                assertTrue("file-only-message" in Files.readString(exclusiveFile, StandardCharsets.UTF_8))

                val appender = assertNotNull(handle.fileAppender)
                val policy = assertNotNull(handle.rollingPolicy)
                handle.close()

                assertSame(env.stdoutAppender, env.root.getAppender(CloudBackendLoggingOptions.StdoutAppenderName))
                assertNull(env.root.getAppender(CloudBackendLoggingOptions.FileAppenderName))
                assertFalse(appender.isStarted)
                assertFalse(policy.isStarted)
                assertTrue(env.context.isStarted)

                env.context.getLogger("test.exclusive").info("after-close-stdout-message")
                assertTrue("after-close-stdout-message" in env.stdoutText())
                assertFalse("after-close-stdout-message" in Files.readString(exclusiveFile, StandardCharsets.UTF_8))
            }
        }
    }

    test("unwritable paths, invalid paths, non-Logback factories, and policy start errors fall back to STDOUT with one warning") {
        // Non-Logback SLF4J factory falls back safely without throwing.
        val nopHandle = CloudBackendLogging.install(
            env = { key -> if (key == CloudBackendLoggingOptions.LogDirEnv) "/tmp/unused" else null },
            loggerFactory = NOPLoggerFactory(),
        )
        assertNull(nopHandle.activeFilePath)
        nopHandle.close()

        withTempDir("kodex-log-fallback-") { dir ->
            // Case A: KODEX_LOG_FILE points to an existing directory
            IsolatedLoggingContext().use { env ->
                val map = mapOf(
                    CloudBackendLoggingOptions.LogFileEnv to dir.toString(),
                    CloudBackendLoggingOptions.LogStdoutEnv to "false",
                )
                val handle = CloudBackendLogging.install(env = map::get, loggerFactory = env.context)
                assertNull(handle.activeFilePath)
                assertNotNull(env.root.getAppender(CloudBackendLoggingOptions.StdoutAppenderName))
                assertEquals(0, countFileAppenders(env.root))
                val warnings = env.capturedEvents.list.filter { it.level == Level.WARN }
                assertEquals(1, warnings.size)
                assertTrue("keeping STDOUT" in warnings.single().formattedMessage)
            }

            // Case B: Parent path is an existing regular file (unwritable directory creation)
            IsolatedLoggingContext().use { env ->
                val blockingFile = dir.resolve("not-a-directory")
                Files.writeString(blockingFile, "occupied")
                val map = mapOf(
                    CloudBackendLoggingOptions.LogFileEnv to blockingFile.resolve("cloud-backend.log").toString(),
                    CloudBackendLoggingOptions.LogStdoutEnv to "false",
                )
                val handle = CloudBackendLogging.install(env = map::get, loggerFactory = env.context)
                assertNull(handle.activeFilePath)
                assertNotNull(env.root.getAppender(CloudBackendLoggingOptions.StdoutAppenderName))
                assertEquals(0, countFileAppenders(env.root))
                assertEquals(1, env.capturedEvents.list.count { it.level == Level.WARN })
            }

            // Case C: Illegal path characters (NUL byte)
            IsolatedLoggingContext().use { env ->
                val map = mapOf(
                    CloudBackendLoggingOptions.LogFileEnv to "${dir}/bad\u0000name.log",
                    CloudBackendLoggingOptions.LogStdoutEnv to "false",
                )
                val handle = CloudBackendLogging.install(env = map::get, loggerFactory = env.context)
                assertNull(handle.activeFilePath)
                assertNotNull(env.root.getAppender(CloudBackendLoggingOptions.StdoutAppenderName))
                assertEquals(0, countFileAppenders(env.root))
                assertEquals(1, env.capturedEvents.list.count { it.level == Level.WARN })
            }

            // Case D: Policy fails to start (totalSizeCap < maxFileSize causes Logback Status.ERROR); half-initialized components are stopped.
            IsolatedLoggingContext().use { env ->
                val file = dir.resolve("invalid-cap.log")
                val map = mapOf(
                    CloudBackendLoggingOptions.LogFileEnv to file.toString(),
                    CloudBackendLoggingOptions.LogStdoutEnv to "false",
                )
                val handle = CloudBackendLogging.install(
                    env = map::get,
                    loggerFactory = env.context,
                    options = CloudBackendLoggingOptions(
                        maxFileSize = FileSize(4096),
                        totalSizeCap = FileSize(1024),
                    ),
                )
                assertNull(handle.activeFilePath)
                assertNotNull(env.root.getAppender(CloudBackendLoggingOptions.StdoutAppenderName))
                assertEquals(0, countFileAppenders(env.root))
                assertEquals(1, env.capturedEvents.list.count { it.level == Level.WARN })
            }
        }
    }

    test("repeated install is idempotent, close is idempotent, and ServeCommand cleans up on startup failure") {
        withTempDir("kodex-log-idempotent-") { dir ->
            IsolatedLoggingContext().use { env ->
                val map = mapOf(
                    CloudBackendLoggingOptions.LogDirEnv to dir.toString(),
                    CloudBackendLoggingOptions.LogStdoutEnv to "false",
                )
                val first = CloudBackendLogging.install(env = map::get, loggerFactory = env.context)
                val second = CloudBackendLogging.install(env = map::get, loggerFactory = env.context)
                assertEquals(1, countFileAppenders(env.root))
                assertNull(second.activeFilePath)

                // Closing the duplicate no-op handle must not disturb the active handle.
                second.close()
                assertEquals(1, countFileAppenders(env.root))
                assertNull(env.root.getAppender(CloudBackendLoggingOptions.StdoutAppenderName))

                // Closing the real handle detaches and stops it, restores STDOUT, and is idempotent.
                first.close()
                first.close()
                assertEquals(0, countFileAppenders(env.root))
                assertSame(env.stdoutAppender, env.root.getAppender(CloudBackendLoggingOptions.StdoutAppenderName))

                // Re-installing after close works cleanly.
                val third = CloudBackendLogging.install(env = map::get, loggerFactory = env.context)
                assertEquals(1, countFileAppenders(env.root))
                third.close()
                assertEquals(0, countFileAppenders(env.root))
                assertSame(env.stdoutAppender, env.root.getAppender(CloudBackendLoggingOptions.StdoutAppenderName))
            }

            // ServeCommand.run installs logging before serve() and releases it when serve() throws.
            val globalContext = LoggerFactory.getILoggerFactory() as LoggerContext
            val globalRoot = globalContext.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
            val hadStdoutBefore = globalRoot.getAppender(CloudBackendLoggingOptions.StdoutAppenderName) != null
            var seenFileAppenderInsideServe = false
            var seenStdoutDetachedInsideServe = false
            val serve = object : ServeCommand() {
                override fun serve(serverConfig: CloudBackendServerConfig) {
                    seenFileAppenderInsideServe = globalRoot.getAppender(CloudBackendLoggingOptions.FileAppenderName) != null
                    seenStdoutDetachedInsideServe = globalRoot.getAppender(CloudBackendLoggingOptions.StdoutAppenderName) == null
                    throw IllegalStateException("simulated startup failure")
                }
            }
            val serveFile = dir.resolve("serve-command.log")
            val envMap = mapOf(
                CloudBackendLoggingOptions.LogFileEnv to serveFile.toString(),
                CloudBackendLoggingOptions.LogStdoutEnv to "false",
            )
            assertFailsWith<IllegalStateException> {
                buildCloudBackendCli(serve)
                    .context { readEnvvar = { envMap[it] } }
                    .parse(listOf("serve", "--insecure-http"))
            }
            assertTrue(seenFileAppenderInsideServe)
            if (hadStdoutBefore) {
                assertTrue(seenStdoutDetachedInsideServe)
                assertNotNull(globalRoot.getAppender(CloudBackendLoggingOptions.StdoutAppenderName))
            }
            assertNull(globalRoot.getAppender(CloudBackendLoggingOptions.FileAppenderName))
        }
    }

    test("small thresholds and controlled clock verify size rollover, daily rollover, gzip archives, maxHistory, and totalSizeCap cleanup") {
        val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC)

        // 1. Size-based rollover produces valid gzip archive without waiting on wall clock.
        withTempDir("kodex-log-size-roll-") { dir ->
            IsolatedLoggingContext().use { env ->
                val active = dir.resolve("size.log")
                val handle = CloudBackendLogging.install(
                    env = { key -> if (key == CloudBackendLoggingOptions.LogFileEnv) active.toString() else null },
                    loggerFactory = env.context,
                    options = CloudBackendLoggingOptions(
                        maxFileSize = FileSize(512),
                        maxHistory = 7,
                        totalSizeCap = FileSize(16 * 1024),
                        cleanHistoryOnStart = true,
                    ),
                )
                val logger = env.context.getLogger("test.size")
                val payload = "X".repeat(120)
                repeat(15) { i -> logger.info("size-roll-entry-$i-$payload") }
                // Closing stops policy and synchronously waits for Logback's compressionFuture.
                handle.close()

                val gzFiles = Files.list(dir).use { stream ->
                    stream.filter { it.fileName.toString().endsWith(".gz") }.sorted().toList()
                }
                assertTrue(gzFiles.isNotEmpty(), "Expected at least one gzip archive from size rollover")
                val combinedDecompressed = gzFiles.joinToString("\n") { readGzipText(it) } +
                    "\n" + Files.readString(active, StandardCharsets.UTF_8)
                assertTrue("size-roll-entry-0-" in combinedDecompressed)
                assertTrue("size-roll-entry-14-" in combinedDecompressed)
            }
        }

        // 2. Daily rollover using controlled clock on TimeBasedFileNamingAndTriggeringPolicyBase.
        withTempDir("kodex-log-daily-roll-") { dir ->
            IsolatedLoggingContext().use { env ->
                val active = dir.resolve("daily.log")
                val handle = CloudBackendLogging.install(
                    env = { key -> if (key == CloudBackendLoggingOptions.LogFileEnv) active.toString() else null },
                    loggerFactory = env.context,
                    options = CloudBackendLoggingOptions(
                        maxFileSize = FileSize(64 * 1024),
                        maxHistory = 7,
                        totalSizeCap = FileSize(256 * 1024),
                        cleanHistoryOnStart = true,
                    ),
                )
                val policy = assertNotNull(handle.rollingPolicy)
                val triggering = policy.timeBasedFileNamingAndTriggeringPolicy as TimeBasedFileNamingAndTriggeringPolicyBase<*>
                val startDayUtc = java.time.Instant.ofEpochMilli(triggering.currentTime).atZone(ZoneOffset.UTC).toLocalDate()
                val logger = env.context.getLogger("test.daily")
                logger.info("day-zero-marker")

                val nextDayNoonMillis = startDayUtc.plusDays(1).atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
                triggering.currentTime = nextDayNoonMillis
                logger.info("day-one-marker")
                handle.close()

                val expectedArchive = dir.resolve("daily.log.${dateFormat.format(startDayUtc)}.0.gz")
                assertTrue(Files.isRegularFile(expectedArchive), "Expected daily archive $expectedArchive")
                assertTrue("day-zero-marker" in readGzipText(expectedArchive))
                assertTrue("day-one-marker" in Files.readString(active, StandardCharsets.UTF_8))
            }
        }

        // 3. maxHistory retention cleanup on start removes archives older than maxHistory days while keeping recent ones.
        withTempDir("kodex-log-history-clean-") { dir ->
            val todayUtc = LocalDate.now(ZoneOffset.UTC)
            val active = dir.resolve("history.log")
            val oldArchive1 = dir.resolve("history.log.${dateFormat.format(todayUtc.minusDays(12))}.0.gz")
            val oldArchive2 = dir.resolve("history.log.${dateFormat.format(todayUtc.minusDays(10))}.0.gz")
            val recentArchive = dir.resolve("history.log.${dateFormat.format(todayUtc.minusDays(1))}.0.gz")
            Files.write(oldArchive1, ByteArray(128) { 1 })
            Files.write(oldArchive2, ByteArray(128) { 2 })
            Files.write(recentArchive, ByteArray(128) { 3 })

            IsolatedLoggingContext().use { env ->
                val handle = CloudBackendLogging.install(
                    env = { key -> if (key == CloudBackendLoggingOptions.LogFileEnv) active.toString() else null },
                    loggerFactory = env.context,
                    options = CloudBackendLoggingOptions(
                        maxFileSize = FileSize(512),
                        maxHistory = 3,
                        totalSizeCap = FileSize(64 * 1024),
                        cleanHistoryOnStart = true,
                    ),
                )
                // Closing synchronously awaits TimeBasedRollingPolicy's cleanUpFuture.
                handle.close()
            }

            assertFalse(Files.exists(oldArchive1), "Expected 12-day-old archive to be removed")
            assertFalse(Files.exists(oldArchive2), "Expected 10-day-old archive to be removed")
            assertTrue(Files.exists(recentArchive), "Expected 1-day-old archive to remain")
        }

        // 4. totalSizeCap cleanup removes oldest archives when total archive bytes exceed cap.
        withTempDir("kodex-log-cap-clean-") { dir ->
            val todayUtc = LocalDate.now(ZoneOffset.UTC)
            val active = dir.resolve("cap.log")
            val dayMinus3 = dir.resolve("cap.log.${dateFormat.format(todayUtc.minusDays(3))}.0.gz")
            val dayMinus2 = dir.resolve("cap.log.${dateFormat.format(todayUtc.minusDays(2))}.0.gz")
            val dayMinus1 = dir.resolve("cap.log.${dateFormat.format(todayUtc.minusDays(1))}.0.gz")
            Files.write(dayMinus3, ByteArray(900) { 1 })
            Files.write(dayMinus2, ByteArray(900) { 2 })
            Files.write(dayMinus1, ByteArray(900) { 3 })

            IsolatedLoggingContext().use { env ->
                val handle = CloudBackendLogging.install(
                    env = { key -> if (key == CloudBackendLoggingOptions.LogFileEnv) active.toString() else null },
                    loggerFactory = env.context,
                    options = CloudBackendLoggingOptions(
                        maxFileSize = FileSize(512),
                        maxHistory = 7,
                        totalSizeCap = FileSize(1_500),
                        cleanHistoryOnStart = true,
                    ),
                )
                handle.close()
            }

            val remaining = listOf(dayMinus3, dayMinus2, dayMinus1).filter { Files.exists(it) }
            val totalRemainingBytes = remaining.sumOf { Files.size(it) }
            assertTrue(totalRemainingBytes <= 1_500L, "Remaining archive bytes $totalRemainingBytes exceeded 1500")
            assertTrue(Files.exists(dayMinus1), "Newest archive must be retained")
            assertFalse(Files.exists(dayMinus3), "Oldest archive must be evicted first")
        }
    }
}
