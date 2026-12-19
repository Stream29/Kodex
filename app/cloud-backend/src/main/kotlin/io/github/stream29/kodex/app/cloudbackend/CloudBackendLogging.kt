package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.Appender
import ch.qos.logback.core.OutputStreamAppender
import ch.qos.logback.core.rolling.RollingFileAppender
import ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy
import ch.qos.logback.core.status.Status
import ch.qos.logback.core.status.StatusListener
import ch.qos.logback.core.util.FileSize
import org.slf4j.ILoggerFactory
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

internal data class CloudBackendLoggingOptions(
    val maxFileSize: FileSize = DefaultMaxFileSize,
    val maxHistory: Int = DefaultMaxHistory,
    val totalSizeCap: FileSize = DefaultTotalSizeCap,
    val cleanHistoryOnStart: Boolean = DefaultCleanHistoryOnStart,
) {
    companion object {
        const val LogFileEnv: String = "KODEX_LOG_FILE"
        const val LogDirEnv: String = "KODEX_LOG_DIR"
        const val LogStdoutEnv: String = "KODEX_LOG_STDOUT"

        const val DefaultLogFileName: String = "cloud-backend.log"
        const val DefaultMaxFileSizeText: String = "50MB"
        val DefaultMaxFileSize: FileSize = FileSize.valueOf(DefaultMaxFileSizeText)
        const val DefaultMaxHistory: Int = 7
        const val DefaultTotalSizeCapText: String = "512MB"
        val DefaultTotalSizeCap: FileSize = FileSize.valueOf(DefaultTotalSizeCapText)
        const val DefaultCleanHistoryOnStart: Boolean = true
        const val StdoutAppenderName: String = "STDOUT"
        const val FileAppenderName: String = "CLOUD_BACKEND_FILE"
        const val ArchivePatternSuffix: String = ".%d{yyyy-MM-dd,UTC}.%i.gz"
        const val DefaultPattern: String =
            "%d{yyyy-MM-dd'T'HH:mm:ss.SSS'Z', UTC} [%thread] %-5level [req=%X{requestId:--}] %logger{36} - %msg%n"
    }
}

internal interface CloudBackendLoggingHandle : AutoCloseable {
    val activeFilePath: Path?
    val fileAppender: RollingFileAppender<ILoggingEvent>?
    val rollingPolicy: SizeAndTimeBasedRollingPolicy<ILoggingEvent>?
    val detachedStdout: Boolean

    override fun close()

    object NoOp : CloudBackendLoggingHandle {
        override val activeFilePath: Path? = null
        override val fileAppender: RollingFileAppender<ILoggingEvent>? = null
        override val rollingPolicy: SizeAndTimeBasedRollingPolicy<ILoggingEvent>? = null
        override val detachedStdout: Boolean = false
        override fun close(): Unit = Unit
    }
}

/**
 * Configures optional rolling file output on the active Logback [LoggerContext] without resetting
 * existing configuration or requiring Janino. Only invoked by `ServeCommand.run`.
 */
internal object CloudBackendLogging {
    fun install(
        env: (String) -> String? = System::getenv,
        loggerFactory: ILoggerFactory = LoggerFactory.getILoggerFactory(),
        options: CloudBackendLoggingOptions = CloudBackendLoggingOptions(),
    ): CloudBackendLoggingHandle {
        val rawFile = env(CloudBackendLoggingOptions.LogFileEnv)?.trim()?.takeIf { it.isNotEmpty() }
        val rawDir = env(CloudBackendLoggingOptions.LogDirEnv)?.trim()?.takeIf { it.isNotEmpty() }
        if (rawFile == null && rawDir == null) {
            // Neither file nor directory is configured: stay on STDOUT only, create nothing,
            // and ignore KODEX_LOG_STDOUT=false.
            return CloudBackendLoggingHandle.NoOp
        }

        val disableStdout = env(CloudBackendLoggingOptions.LogStdoutEnv)?.trim().equals("false", ignoreCase = true)
        val context = loggerFactory as? LoggerContext
        if (context == null) {
            loggerFactory.getLogger(CloudBackendLogging::class.java.name)
                .warn("Skipping cloud backend file logging because active SLF4J factory is not Logback LoggerContext.")
            return CloudBackendLoggingHandle.NoOp
        }

        return synchronized(context) {
            val root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
            if (root.getAppender(CloudBackendLoggingOptions.FileAppenderName) != null) {
                return@synchronized CloudBackendLoggingHandle.NoOp
            }

            var encoder: PatternLayoutEncoder? = null
            var policy: SizeAndTimeBasedRollingPolicy<ILoggingEvent>? = null
            var appender: RollingFileAppender<ILoggingEvent>? = null
            var detachedStdout: Appender<ILoggingEvent>? = null
            val callerThread = Thread.currentThread()
            val configErrors = CopyOnWriteArrayList<String>()
            val statusListener = object : StatusListener {
                override fun addStatusEvent(status: Status) {
                    if (Thread.currentThread() === callerThread && status.effectiveLevel >= Status.ERROR) {
                        configErrors.add(status.message ?: "Logback configuration error")
                    }
                }
            }

            context.statusManager?.add(statusListener)
            try {
                val activePath = resolveAndPrepareActivePath(rawFile, rawDir)
                val stdoutAppender = root.getAppender(CloudBackendLoggingOptions.StdoutAppenderName)
                val pattern = extractStdoutPattern(stdoutAppender) ?: CloudBackendLoggingOptions.DefaultPattern

                val createdEncoder = PatternLayoutEncoder().apply {
                    this.context = context
                    this.pattern = pattern
                }
                encoder = createdEncoder

                val createdAppender = RollingFileAppender<ILoggingEvent>().apply {
                    this.context = context
                    this.name = CloudBackendLoggingOptions.FileAppenderName
                    this.file = activePath.toString()
                    this.isAppend = true
                    this.encoder = createdEncoder
                }
                appender = createdAppender

                val createdPolicy = SizeAndTimeBasedRollingPolicy<ILoggingEvent>().apply {
                    this.context = context
                    this.setParent(createdAppender)
                    this.fileNamePattern = "$activePath${CloudBackendLoggingOptions.ArchivePatternSuffix}"
                    this.setMaxFileSize(options.maxFileSize)
                    this.maxHistory = options.maxHistory
                    this.setTotalSizeCap(options.totalSizeCap)
                    this.isCleanHistoryOnStart = options.cleanHistoryOnStart
                }
                policy = createdPolicy
                createdAppender.rollingPolicy = createdPolicy
                createdAppender.triggeringPolicy = createdPolicy

                createdEncoder.start()
                ensureComponentStarted("encoder", createdEncoder.isStarted, configErrors)

                createdPolicy.start()
                ensureComponentStarted("rolling policy", createdPolicy.isStarted, configErrors)

                createdAppender.start()
                ensureComponentStarted(
                    "rolling file appender",
                    createdAppender.isStarted && createdAppender.outputStream != null,
                    configErrors,
                )

                root.addAppender(createdAppender)
                if (disableStdout && stdoutAppender != null && root.detachAppender(stdoutAppender)) {
                    detachedStdout = stdoutAppender
                }

                InstalledHandle(
                    context = context,
                    root = root,
                    activeFilePath = activePath,
                    fileAppender = createdAppender,
                    rollingPolicy = createdPolicy,
                    encoder = createdEncoder,
                    removedStdout = detachedStdout,
                )
            } catch (failure: Exception) {
                restoreAndCleanupPartial(
                    root = root,
                    appender = appender,
                    policy = policy,
                    encoder = encoder,
                    removedStdout = detachedStdout,
                )
                context.getLogger(CloudBackendLogging::class.java)
                    .warn(
                        "Failed to configure cloud backend rolling file logging; keeping STDOUT: {}",
                        failure.businessDiagnostic().singleLineDiagnostic(),
                    )
                CloudBackendLoggingHandle.NoOp
            } finally {
                context.statusManager?.remove(statusListener)
            }
        }
    }

    private fun resolveAndPrepareActivePath(rawFile: String?, rawDir: String?): Path {
        val candidate = try {
            if (rawFile != null) {
                Path.of(rawFile)
            } else {
                Path.of(requireNotNull(rawDir)).resolve(CloudBackendLoggingOptions.DefaultLogFileName)
            }
        } catch (failure: InvalidPathException) {
            throw IOException("Invalid log path configuration.", failure)
        }.toAbsolutePath().normalize()

        if (Files.isDirectory(candidate)) {
            throw IOException("Log file path points to an existing directory: $candidate")
        }
        val parent = candidate.parent
            ?: throw IOException("Log file path has no parent directory: $candidate")
        if (Files.exists(parent) && !Files.isDirectory(parent)) {
            throw IOException("Log parent path is not a directory: $parent")
        }
        Files.createDirectories(parent)
        if (Files.exists(candidate)) {
            if (!Files.isRegularFile(candidate) || !Files.isWritable(candidate)) {
                throw IOException("Log file is not writable: $candidate")
            }
        } else if (!Files.isWritable(parent)) {
            throw IOException("Log directory is not writable: $parent")
        }
        return candidate
    }

    private fun extractStdoutPattern(stdoutAppender: Appender<ILoggingEvent>?): String? {
        val output = stdoutAppender as? OutputStreamAppender<*> ?: return null
        val patternEncoder = output.encoder as? PatternLayoutEncoder ?: return null
        return patternEncoder.pattern?.takeIf { it.isNotBlank() }
    }

    private fun ensureComponentStarted(name: String, started: Boolean, errors: List<String>) {
        if (!started || errors.isNotEmpty()) {
            val detail = errors.firstOrNull() ?: "$name did not start"
            throw IOException("Logback $name failed to start: $detail")
        }
    }

    private fun restoreAndCleanupPartial(
        root: Logger,
        appender: RollingFileAppender<ILoggingEvent>?,
        policy: SizeAndTimeBasedRollingPolicy<ILoggingEvent>?,
        encoder: PatternLayoutEncoder?,
        removedStdout: Appender<ILoggingEvent>?,
    ) {
        if (removedStdout != null && !root.isAttached(removedStdout)) {
            root.addAppender(removedStdout)
        }
        if (appender != null) {
            root.detachAppender(appender)
            runCatching { appender.stop() }
        }
        if (policy != null && policy.isStarted) {
            runCatching { policy.stop() }
        }
        if (encoder != null && encoder.isStarted) {
            runCatching { encoder.stop() }
        }
    }

    private class InstalledHandle(
        private val context: LoggerContext,
        private val root: Logger,
        override val activeFilePath: Path,
        override val fileAppender: RollingFileAppender<ILoggingEvent>,
        override val rollingPolicy: SizeAndTimeBasedRollingPolicy<ILoggingEvent>,
        private val encoder: PatternLayoutEncoder,
        private val removedStdout: Appender<ILoggingEvent>?,
    ) : CloudBackendLoggingHandle {
        private val closed = AtomicBoolean(false)

        override val detachedStdout: Boolean get() = removedStdout != null

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            synchronized(context) {
                if (removedStdout != null && !root.isAttached(removedStdout)) {
                    root.addAppender(removedStdout)
                }
                root.detachAppender(fileAppender)
                runCatching { fileAppender.stop() }
                if (rollingPolicy.isStarted) {
                    runCatching { rollingPolicy.stop() }
                }
                if (encoder.isStarted) {
                    runCatching { encoder.stop() }
                }
            }
        }
    }
}
