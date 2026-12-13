import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.charset.StandardCharsets
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import javax.inject.Inject
import org.gradle.api.Action
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.logging.Logger
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.build.event.BuildEventsListenerRegistry
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationCompletionListener
import org.gradle.tooling.events.task.TaskFinishEvent
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest

internal const val KODEX_TB_PROJECT_REL_PATH_ENV: String = "KODEX_TB_PROJECT_REL_PATH"
private const val TEST_BALLOON_PLUGIN_ID: String = "de.infix.testBalloon"
private const val KODEX_KARMA_BRIDGE_APPLIED_KEY: String = "kodex.karmaBridgeApplied"
private const val KODEX_KARMA_GUARD_SERVICE_NAME: String = "kodexKarmaTestBalloonGuard"
private const val KARMA_CONFIG_DIR_NAME: String = "karma.config.d"
private const val TEST_BALLOON_PARAMETERS_FILE_NAME: String = "testBalloonParameters.js"
private const val META_CREATED_DIR_LINE: String = "createdConfigDir=true"
private const val MAX_PARAMETERS_FILE_BYTES: Long = 1_048_576L

private val TEST_BALLOON_ENV_INPUT_NAMES: List<String> = listOf(
    "TESTBALLOON_INCLUDE_PATTERNS",
    "TESTBALLOON_EXCLUDE_PATTERNS",
    "TESTBALLOON_REPORTING",
    "TESTBALLOON_REPORTING_PATH_LIMIT",
    "TESTBALLOON_REPORTING_PATH_LIMIT_BELOW_TOP_LEVEL",
)

private val TEST_BALLOON_GRADLE_PROPERTY_INPUT_NAMES: List<String> = listOf(
    "testBalloon.reportingMode",
    "testBalloon.reportingPathLimit",
    "testBalloon.browserSafeEnvironmentPattern",
)

private val PARAMETER_ENTRY_LINE_REGEX: Regex =
    Regex("""^    ([A-Za-z_][A-Za-z0-9_]*): "(?:\\.|[^"\\])*"(,?)$""")

private val NON_SAFE_LOCK_KEY_CHARS: Regex = Regex("[^A-Za-z0-9._-]")

/**
 * Configures shared ChromeHeadless Karma settings and bridges TestBalloon browser selection
 * parameters without relying on `config.basePath` or absolute machine paths.
 */
@OptIn(ExperimentalWasmDsl::class)
internal fun KotlinMultiplatformExtension.configureWasmBrowserKarma(project: Project) {
    val sharedKarmaConfigDir = project.layout.settingsDirectory.dir("gradle/wasm-karma.config.d").asFile
    wasmJs {
        browser {
            testTask {
                useKarma {
                    useChromeHeadless()
                    useConfigDirectory(sharedKarmaConfigDir)
                }
            }
        }
    }
    project.configureTestBalloonKarmaBridge()
}

internal fun Project.configureTestBalloonKarmaBridge() {
    val project = this
    if (project.extensions.extraProperties.has(KODEX_KARMA_BRIDGE_APPLIED_KEY)) return
    project.extensions.extraProperties.set(KODEX_KARMA_BRIDGE_APPLIED_KEY, true)

    project.tasks.withType(KotlinJsTest::class.java).configureEach {
        cleanJunitXmlReportOnExecute()
    }

    project.pluginManager.withPlugin(TEST_BALLOON_PLUGIN_ID) {
        project.plugins.apply(KodexKarmaCleanupPlugin::class.java)

        val repoRoot = project.layout.settingsDirectory.asFile.toPath().toAbsolutePath().normalize()
        val projectDir = project.layout.projectDirectory.asFile.toPath().toAbsolutePath().normalize()
        val relPath = repoRoot.relativize(projectDir).toString().replace('\\', '/').ifEmpty { "." }
        require(!relPath.startsWith("..") && !Path.of(relPath).isAbsolute) {
            "Project directory $projectDir must reside inside settings root $repoRoot"
        }
        val projectDirPath = projectDir.toString()
        val guardStateDirPath = project.layout.settingsDirectory
            .dir("build/tmp/kodex-karma-guards")
            .asFile
            .toPath()
            .toAbsolutePath()
            .normalize()
            .toString()
        val buildPathPrefix = if (project.gradle.parent == null) {
            ""
        } else {
            ":${project.layout.settingsDirectory.asFile.name}"
        }

        val browserTestTaskRegex = Regex(
            project.providers.gradleProperty("testBalloon.browserTestTaskRegex").orNull ?: "BrowserTest$",
        )
        val guardService = project.gradle.sharedServices.registerIfAbsent(
            KODEX_KARMA_GUARD_SERVICE_NAME,
            KodexKarmaGuardService::class.java,
        ) {}
        val projectMutexService = project.gradle.sharedServices.registerIfAbsent(
            "kodexKarmaProjectMutex-${karmaLockKey(relPath)}",
            KodexKarmaProjectMutexService::class.java,
        ) {
            maxParallelUsages.set(1)
        }

        project.tasks.withType(KotlinJsTest::class.java).configureEach {
            val task = this
            if (!browserTestTaskRegex.containsMatchIn(task.name)) return@configureEach

            task.environment(KODEX_TB_PROJECT_REL_PATH_ENV, relPath)
            task.inputs.property("kodex.testBalloon.projectRelPath", relPath)
            task.usesService(guardService)
            task.usesService(projectMutexService)

            for (envName in TEST_BALLOON_ENV_INPUT_NAMES) {
                val value = project.providers.environmentVariable(envName).orElse("").get()
                if (envName == "TESTBALLOON_INCLUDE_PATTERNS" || envName == "TESTBALLOON_EXCLUDE_PATTERNS") {
                    TestBalloonSelectors.validatePatternList(value, source = envName)
                }
                task.inputs.property("kodex.testBalloon.env.$envName", value)
            }
            for (propertyName in TEST_BALLOON_GRADLE_PROPERTY_INPUT_NAMES) {
                val value = project.providers.gradleProperty(propertyName).orElse("").get()
                task.inputs.property("kodex.testBalloon.prop.$propertyName", value)
            }
        }

        // Snapshot task-level Gradle TestFilter selections before TestBalloon's taskGraph.whenReady clears them.
        project.afterEvaluate {
            project.tasks.withType(KotlinJsTest::class.java).configureEach {
                val task = this
                if (!browserTestTaskRegex.containsMatchIn(task.name)) return@configureEach
                val includePatterns = task.filter.includePatterns.sorted()
                val excludePatterns = task.filter.excludePatterns.sorted()
                for (pattern in includePatterns) {
                    TestBalloonSelectors.validateSinglePattern(pattern, source = "${task.path}.filter.includePatterns")
                }
                for (pattern in excludePatterns) {
                    TestBalloonSelectors.validateSinglePattern(pattern, source = "${task.path}.filter.excludePatterns")
                }
                task.inputs.property("kodex.testBalloon.filter.includePatterns", includePatterns)
                task.inputs.property("kodex.testBalloon.filter.excludePatterns", excludePatterns)
            }
        }

        // Registered inside withPlugin(TEST_BALLOON_PLUGIN_ID), so this runs strictly after
        // TestBalloon's own taskGraph.whenReady listener. Calling doFirst here therefore prepends
        // our guard before TestBalloon writes testBalloonParameters.js, and doLast appends after
        // TestBalloon's own cleanup action.
        project.gradle.taskGraph.whenReady {
            val graph = this
            project.tasks.withType(KotlinJsTest::class.java).configureEach {
                val task = this
                if (!browserTestTaskRegex.containsMatchIn(task.name)) return@configureEach
                if (!graph.hasTask(task)) return@configureEach
                val taskIdentityPath = "$buildPathPrefix${task.path}"
                task.doFirst(
                    "kodexAcquireKarmaTestBalloonGuard",
                    AcquireKarmaGuardAction(
                        taskIdentityPath = taskIdentityPath,
                        projectRelPath = relPath,
                        projectDirPath = projectDirPath,
                        guardStateDirPath = guardStateDirPath,
                        guardService = guardService,
                    ),
                )
                task.doLast(
                    "kodexReleaseKarmaTestBalloonGuard",
                    ReleaseKarmaGuardAction(
                        taskIdentityPath = taskIdentityPath,
                        guardService = guardService,
                    ),
                )
            }
        }
    }
}

public open class KodexKarmaCleanupPlugin @Inject constructor(
    private val buildEventsListenerRegistry: BuildEventsListenerRegistry,
) : Plugin<Project> {
    override fun apply(target: Project) {
        val guardService = target.gradle.sharedServices.registerIfAbsent(
            KODEX_KARMA_GUARD_SERVICE_NAME,
            KodexKarmaGuardService::class.java,
        ) {}
        buildEventsListenerRegistry.onTaskCompletion(guardService)
    }
}

public abstract class KodexKarmaProjectMutexService : BuildService<BuildServiceParameters.None>

public abstract class KodexKarmaGuardService :
    BuildService<BuildServiceParameters.None>,
    OperationCompletionListener,
    AutoCloseable {

    private val projectSemaphores: ConcurrentHashMap<String, Semaphore> = ConcurrentHashMap()
    private val activeLeasesByTask: ConcurrentHashMap<String, ActiveKarmaLease> = ConcurrentHashMap()

    public fun acquireAndPrepare(
        taskPath: String,
        projectRelPath: String,
        projectDir: Path,
        guardStateDir: Path,
        logger: Logger,
    ) {
        val lockKey = karmaLockKey(projectRelPath)
        val semaphore = projectSemaphores.computeIfAbsent(lockKey) { Semaphore(1, true) }
        semaphore.acquire()

        var channel: FileChannel? = null
        var fileLock: FileLock? = null
        try {
            Files.createDirectories(guardStateDir)
            val lockFile = guardStateDir.resolve("$lockKey.lock")
            val openedChannel = FileChannel.open(
                lockFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
            )
            channel = openedChannel
            val acquiredLock = openedChannel.tryLock() ?: run {
                logger.lifecycle(
                    "Waiting for active Kodex Karma TestBalloon run in '{}' to finish...",
                    projectRelPath,
                )
                openedChannel.lock()
            }
            fileLock = acquiredLock

            val metaFile = guardStateDir.resolve("$lockKey.meta")
            val karmaConfigDir = projectDir.resolve(KARMA_CONFIG_DIR_NAME)
            val parameterFile = karmaConfigDir.resolve(TEST_BALLOON_PARAMETERS_FILE_NAME)
            val removeDirIfEmpty = prepareKarmaDirectory(
                karmaConfigDir = karmaConfigDir,
                parameterFile = parameterFile,
                metaFile = metaFile,
                logger = logger,
            )

            val lease = ActiveKarmaLease(
                karmaConfigDir = karmaConfigDir,
                parameterFile = parameterFile,
                metaFile = metaFile,
                removeDirIfEmpty = removeDirIfEmpty,
                fileLock = acquiredLock,
                fileChannel = openedChannel,
                semaphore = semaphore,
            )
            val previous = activeLeasesByTask.put(taskPath, lease)
            if (previous != null) {
                cleanupLease(previous)
            }
        } catch (failure: Throwable) {
            runCatching { fileLock?.release() }
            runCatching { channel?.close() }
            semaphore.release()
            throw failure
        }
    }

    public fun releaseAndCleanup(taskPath: String) {
        val lease = activeLeasesByTask.remove(taskPath) ?: return
        cleanupLease(lease)
    }

    override fun onFinish(event: FinishEvent) {
        if (event !is TaskFinishEvent) return
        releaseAndCleanup(event.descriptor.taskPath)
    }

    override fun close() {
        val remainingKeys = activeLeasesByTask.keys.toList()
        for (taskPath in remainingKeys) {
            releaseAndCleanup(taskPath)
        }
    }

    private fun prepareKarmaDirectory(
        karmaConfigDir: Path,
        parameterFile: Path,
        metaFile: Path,
        logger: Logger,
    ): Boolean {
        val metaIndicatesCreatedDir = Files.isRegularFile(metaFile, LinkOption.NOFOLLOW_LINKS) &&
            runCatching { Files.readString(metaFile, StandardCharsets.UTF_8).trim() == META_CREATED_DIR_LINE }
                .getOrDefault(false)

        val dirExistedInitially = Files.exists(karmaConfigDir, LinkOption.NOFOLLOW_LINKS)
        var cleanedStaleFile = false
        if (Files.exists(parameterFile, LinkOption.NOFOLLOW_LINKS)) {
            if (!isTestBalloonGeneratedParametersFile(parameterFile)) {
                throw GradleException(
                    "Refusing to overwrite or delete unrecognized non-TestBalloon file: $parameterFile",
                )
            }
            logger.warn(
                "Cleaning stale TestBalloon Karma parameters left from an interrupted run: {}",
                parameterFile,
            )
            Files.deleteIfExists(parameterFile)
            cleanedStaleFile = true
        }

        val dirEmptyAfterStaleCleanup = cleanedStaleFile && isDirectoryEmpty(karmaConfigDir)
        val removeDirIfEmpty = !dirExistedInitially || metaIndicatesCreatedDir || dirEmptyAfterStaleCleanup
        if (removeDirIfEmpty) {
            Files.writeString(
                metaFile,
                "$META_CREATED_DIR_LINE\n",
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
            )
        } else {
            Files.deleteIfExists(metaFile)
        }
        return removeDirIfEmpty
    }

    private fun cleanupLease(lease: ActiveKarmaLease) {
        try {
            if (Files.exists(lease.parameterFile, LinkOption.NOFOLLOW_LINKS) &&
                isTestBalloonGeneratedParametersFile(lease.parameterFile)
            ) {
                Files.deleteIfExists(lease.parameterFile)
            }
            if (lease.removeDirIfEmpty && Files.isDirectory(lease.karmaConfigDir, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.deleteIfExists(lease.karmaConfigDir)
                } catch (_: DirectoryNotEmptyException) {
                    // Preserve directory if user files exist inside it.
                }
            }
            runCatching { Files.deleteIfExists(lease.metaFile) }
        } finally {
            runCatching { lease.fileLock.release() }
            runCatching { lease.fileChannel.close() }
            lease.semaphore.release()
        }
    }
}

private class AcquireKarmaGuardAction(
    private val taskIdentityPath: String,
    private val projectRelPath: String,
    private val projectDirPath: String,
    private val guardStateDirPath: String,
    private val guardService: Provider<KodexKarmaGuardService>,
) : Action<Task> {
    override fun execute(task: Task) {
        guardService.get().acquireAndPrepare(
            taskPath = taskIdentityPath,
            projectRelPath = projectRelPath,
            projectDir = Path.of(projectDirPath),
            guardStateDir = Path.of(guardStateDirPath),
            logger = task.logger,
        )
    }
}

private class ReleaseKarmaGuardAction(
    private val taskIdentityPath: String,
    private val guardService: Provider<KodexKarmaGuardService>,
) : Action<Task> {
    override fun execute(task: Task) {
        guardService.get().releaseAndCleanup(taskIdentityPath)
    }
}

private class ActiveKarmaLease(
    val karmaConfigDir: Path,
    val parameterFile: Path,
    val metaFile: Path,
    val removeDirIfEmpty: Boolean,
    val fileLock: FileLock,
    val fileChannel: FileChannel,
    val semaphore: Semaphore,
)

internal fun isTestBalloonGeneratedParametersFile(file: Path): Boolean {
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false
    if (file.fileName?.toString() != TEST_BALLOON_PARAMETERS_FILE_NAME) return false
    if (file.parent?.fileName?.toString() != KARMA_CONFIG_DIR_NAME) return false
    val size = runCatching { Files.size(file) }.getOrNull() ?: return false
    if (size <= 0L || size > MAX_PARAMETERS_FILE_BYTES) return false
    val lines = runCatching { Files.readAllLines(file, StandardCharsets.UTF_8) }.getOrNull() ?: return false
    if (lines.size < 4) return false
    if (lines.first() != "config.client = config.client || {};") return false
    if (lines[1] != "config.client.env = {") return false
    if (lines.last() != "}") return false

    val entryLines = lines.subList(2, lines.size - 1)
    var hasTestBalloonKey = false
    for ((index, line) in entryLines.withIndex()) {
        val match = PARAMETER_ENTRY_LINE_REGEX.matchEntire(line) ?: return false
        val key = match.groupValues[1]
        val trailingComma = match.groupValues[2]
        val isLastEntry = index == entryLines.lastIndex
        if (isLastEntry && trailingComma.isNotEmpty()) return false
        if (!isLastEntry && trailingComma != ",") return false
        if (key.startsWith("TESTBALLOON_")) {
            hasTestBalloonKey = true
        }
    }
    return hasTestBalloonKey
}

private fun isDirectoryEmpty(dir: Path): Boolean {
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return false
    val stream = Files.newDirectoryStream(dir)
    return try {
        !stream.iterator().hasNext()
    } finally {
        stream.close()
    }
}

private fun karmaLockKey(projectRelPath: String): String {
    val slug = projectRelPath.replace(NON_SAFE_LOCK_KEY_CHARS, "_").trim('_').ifEmpty { "root" }
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(projectRelPath.toByteArray(StandardCharsets.UTF_8))
    val hashPrefix = HexFormat.of().formatHex(digest).substring(0, 12)
    return "$slug-$hashPrefix"
}
