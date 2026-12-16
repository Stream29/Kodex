import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskProvider
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.targets.js.dsl.KotlinJsBinaryMode
import org.jetbrains.kotlin.gradle.targets.js.ir.JsIrBinary
import org.jetbrains.kotlin.gradle.targets.js.ir.KotlinJsIrTarget
import org.jetbrains.kotlin.gradle.targets.js.npm.npmProject
import org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsRootExtension

internal const val WASM_TEST_SHARDS_PROPERTY: String = "wasmTestShards"
internal const val WASM_SHARDED_TEST_TASK_NAME: String = "wasmJsBrowserShardedTest"
internal const val WASM_SHARDED_REPORT_SUBDIR: String = "test-results/wasmJsBrowserShardedTest"
internal const val RENDERER_PROJECT_PATH: String = ":app-web-renderer"
internal const val DEFAULT_MAX_WASM_TEST_SHARDS: Int = 8
private const val SHARD_INJECT_DUPLICATE_EXECUTE_ENV: String = "KODEX_SHARD_INJECT_DUPLICATE_EXECUTE"
private const val ROOT_NODE_NAME: String = "wasmJsBrowserTest"
private const val SHARD_PROCESS_TIMEOUT_MINUTES: Long = 20L

private val DISALLOWED_SHARD_FILTER_ENV_NAMES: List<String> = listOf(
    "TESTBALLOON_INCLUDE_PATTERNS",
    "TESTBALLOON_EXCLUDE_PATTERNS",
)

private val FORWARDED_SHARD_TESTBALLOON_ENV_NAMES: List<String> = listOf(
    "TESTBALLOON_REPORTING",
    "TESTBALLOON_REPORTING_PATH_LIMIT",
    "TESTBALLOON_REPORTING_PATH_LIMIT_BELOW_TOP_LEVEL",
)

internal fun resolveWasmTestShardsQuota(): Int =
    minOf(DEFAULT_MAX_WASM_TEST_SHARDS, maxOf(2, Runtime.getRuntime().availableProcessors()))

internal fun Project.resolveWasmTestShardsCount(): Int {
    val raw = providers.gradleProperty(WASM_TEST_SHARDS_PROPERTY).orNull?.trim() ?: return 1
    val parsed = raw.toIntOrNull()
        ?: throw GradleException(
            "Invalid -P$WASM_TEST_SHARDS_PROPERTY='$raw': expected an integer in 1..${resolveWasmTestShardsQuota()}.",
        )
    val quota = resolveWasmTestShardsQuota()
    if (parsed < 1) {
        throw GradleException(
            "Invalid -P$WASM_TEST_SHARDS_PROPERTY=$parsed: shard count must be at least 1.",
        )
    }
    if (parsed > quota) {
        throw GradleException(
            "Invalid -P$WASM_TEST_SHARDS_PROPERTY=$parsed: exceeds host shard quota ($quota, max=$DEFAULT_MAX_WASM_TEST_SHARDS).",
        )
    }
    return parsed
}

/**
 * Registers `wasmJsBrowserShardedTest` exclusively on `:app-web-renderer`, sharing the single
 * read-only Wasm test compilation across `N` isolated Node/Karma processes without depending on
 * `wasmJsBrowserTest` or any pre-existing `build/wasm/.../karma.conf.js` / `static/load.mjs`.
 */
internal fun Project.configureRendererWasmSharding(
    shardCount: Int,
): TaskProvider<WasmJsBrowserShardedTestTask> {
    require(path == RENDERER_PROJECT_PATH) {
        "Wasm Karma sharding is only supported for $RENDERER_PROJECT_PATH, got $path."
    }
    val quota = resolveWasmTestShardsQuota()
    require(shardCount in 1..quota) {
        "Invalid shardCount=$shardCount for $path (allowed range: 1..$quota)."
    }

    val targetProject = this
    val projectLayout = layout
    val kmp = extensions.getByType(KotlinMultiplatformExtension::class.java)
    val wasmTarget = kmp.targets.getByName("wasmJs") as KotlinJsIrTarget
    val testCompilation = wasmTarget.compilations.getByName("test")
    val npmProject = testCompilation.npmProject
    val wasmNodeJsRoot = npmProject.nodeJsRoot as? WasmNodeJsRootExtension
        ?: rootProject.extensions.getByType(WasmNodeJsRootExtension::class.java)
    val wasmNodeJsEnvSpec = npmProject.nodeJs

    val disallowedEnv = DISALLOWED_SHARD_FILTER_ENV_NAMES.mapNotNull { envName ->
        providers.environmentVariable(envName).orNull
            ?.takeIf(String::isNotBlank)
            ?.let { envName to it }
    }.toMap()
    val forwardedEnv = FORWARDED_SHARD_TESTBALLOON_ENV_NAMES.mapNotNull { envName ->
        providers.environmentVariable(envName).orNull
            ?.takeIf(String::isNotBlank)
            ?.let { envName to it }
    }.toMap()
    val injectDuplicateSpec = providers.environmentVariable(SHARD_INJECT_DUPLICATE_EXECUTE_ENV).orElse("")

    val shardedTask = tasks.register(WASM_SHARDED_TEST_TASK_NAME, WasmJsBrowserShardedTestTask::class.java) {
        group = "verification"
        description = "Runs $RENDERER_PROJECT_PATH Wasm browser tests across isolated Karma shards using a single read-only Wasm build."

        this.shardCount.set(shardCount)
        maxShardQuota.set(quota)
        for (sourceSet in testCompilation.allKotlinSourceSets) {
            testSourceFiles.from(sourceSet.kotlin.matching { include("**/*.kt") })
        }
        npmProjectDir.set(npmProject.dir)
        npmNodeModulesDir.set(npmProject.nodeModulesDir)
        npmToolingNodeModulesDir.set(wasmNodeJsRoot.toolingInstallTaskProvider.flatMap { it.nodeModules })
        nodeExecutable.set(wasmNodeJsEnvSpec.executable)
        shardReporterScript.set(projectLayout.settingsDirectory.file("gradle/wasm-karma.config.d/shard-junit-reporter.js"))
        esModulesConfigFile.set(projectLayout.settingsDirectory.file("gradle/wasm-karma.config.d/es-modules.js"))
        moduleKarmaConfigs.from(projectLayout.projectDirectory.dir("src/wasmJsTest/karma.config.d").asFileTree.matching {
            include("*.js")
        })
        shardWorkDir.set(projectLayout.buildDirectory.dir("tmp/wasm-shards"))
        historyTimingFile.set(projectLayout.buildDirectory.file("tmp/wasm-shards/suite-outer-timings.json"))
        junitXmlOutputDir.set(projectLayout.buildDirectory.dir(WASM_SHARDED_REPORT_SUBDIR))
        disallowedFilterEnvVars.set(disallowedEnv)
        forwardedTestBalloonEnvVars.set(forwardedEnv)
        injectDuplicateExecuteSpec.set(injectDuplicateSpec)

        dependsOn(with(wasmNodeJsEnvSpec) { targetProject.nodeJsSetupTaskProvider })
        dependsOn(wasmNodeJsRoot.packageManagerExtension.map { it.preInstallTasks })
        dependsOn(wasmNodeJsRoot.npmInstallTaskProvider)
        dependsOn(wasmNodeJsRoot.toolingInstallTaskProvider)
        dependsOn(testCompilation.processResourcesTaskName)
    }

    testCompilation.binaries
        .withType(JsIrBinary::class.java)
        .matching { binary ->
            binary.compilation.name == testCompilation.name &&
                binary.mode == KotlinJsBinaryMode.DEVELOPMENT
        }
        .configureEach {
            val binary = this
            shardedTask.configure {
                dependsOn(binary.linkSyncTask)
                compiledOutputDir.set(projectLayout.dir(binary.linkSyncTask.flatMap { it.destinationDirectory }))
                testEntryFile.set(binary.mainFileSyncPath)
            }
        }

    if (shardCount > 1) {
        tasks.named("wasmJsBrowserTest", KotlinJsTest::class.java).configure {
            dependsOn(shardedTask)
            onlyIf("Delegated to $WASM_SHARDED_TEST_TASK_NAME (-P$WASM_TEST_SHARDS_PROPERTY=$shardCount)") { _ -> false }
        }
    }

    return shardedTask
}

@DisableCachingByDefault(because = "Browser-based Karma sharded execution depends on host Chrome runtime")
public abstract class WasmJsBrowserShardedTestTask : DefaultTask() {
    @get:Input
    public abstract val shardCount: Property<Int>

    @get:Input
    public abstract val maxShardQuota: Property<Int>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val testSourceFiles: ConfigurableFileCollection

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val compiledOutputDir: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val testEntryFile: RegularFileProperty

    @get:Internal
    public abstract val npmProjectDir: DirectoryProperty

    @get:Internal
    public abstract val npmNodeModulesDir: DirectoryProperty

    @get:Internal
    public abstract val npmToolingNodeModulesDir: DirectoryProperty

    @get:Internal
    public abstract val nodeExecutable: Property<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val shardReporterScript: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val moduleKarmaConfigs: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    public abstract val esModulesConfigFile: RegularFileProperty

    @get:Internal
    public abstract val shardWorkDir: DirectoryProperty

    @get:Internal
    public abstract val historyTimingFile: RegularFileProperty

    @get:OutputDirectory
    public abstract val junitXmlOutputDir: DirectoryProperty

    @get:Input
    public abstract val disallowedFilterEnvVars: MapProperty<String, String>

    @get:Input
    public abstract val forwardedTestBalloonEnvVars: MapProperty<String, String>

    @get:Input
    public abstract val injectDuplicateExecuteSpec: Property<String>

    @TaskAction
    public fun runShardedTests() {
        val requestedShards = shardCount.get()
        val configuredQuota = maxShardQuota.get()
        if (requestedShards < 1 || requestedShards > configuredQuota) {
            throw GradleException(
                "Invalid -P$WASM_TEST_SHARDS_PROPERTY=$requestedShards (allowed range: 1..$configuredQuota).",
            )
        }

        val leakedFilters = LinkedHashMap<String, String>()
        for ((key, value) in disallowedFilterEnvVars.get()) {
            if (value.isNotBlank()) leakedFilters[key] = value
        }
        for (envName in DISALLOWED_SHARD_FILTER_ENV_NAMES) {
            val runtimeVal = System.getenv(envName)
            if (!runtimeVal.isNullOrBlank()) {
                leakedFilters.putIfAbsent(envName, runtimeVal)
            }
        }
        if (leakedFilters.isNotEmpty()) {
            throw GradleException(
                "$WASM_SHARDED_TEST_TASK_NAME owns TESTBALLOON_INCLUDE_PATTERNS partitioning and rejects external filter env vars: " +
                    leakedFilters.keys.sorted().joinToString(", "),
            )
        }

        val nodeExe = nodeExecutable.get()
        if ((nodeExe.contains('/') || nodeExe.contains('\\')) && !File(nodeExe).isFile) {
            throw GradleException("Configured Wasm Node executable does not exist: $nodeExe")
        }
        val toolingNodeModules = npmToolingNodeModulesDir.get().asFile.canonicalFile
        val karmaBin = toolingNodeModules.resolve("karma/bin/karma")
        if (!karmaBin.isFile) {
            throw GradleException("KGP Karma executable is missing under tooling node_modules: ${karmaBin.absolutePath}")
        }
        val projectNodeModules = npmNodeModulesDir.get().asFile.canonicalFile
        val npmDir = npmProjectDir.get().asFile.canonicalFile
        val compiledDir = compiledOutputDir.get().asFile.canonicalFile
        val entryFile = testEntryFile.get().asFile.canonicalFile
        if (!entryFile.isFile) {
            throw GradleException("Compiled Wasm test entry file is missing: ${entryFile.absolutePath}")
        }
        val reporterFile = shardReporterScript.get().asFile.canonicalFile
        val moduleConfig = moduleKarmaConfigs.files.sortedBy { it.name }.joinToString("\n") { it.readText() }
        if (!reporterFile.isFile) {
            throw GradleException("Shard Karma reporter script is missing: ${reporterFile.absolutePath}")
        }

        val discoveredSuites = discoverTopLevelWasmSuites(testSourceFiles.files)
        if (discoveredSuites.isEmpty()) {
            throw GradleException("No top-level TestBalloon testSuite declarations discovered in test sources.")
        }
        if (requestedShards > discoveredSuites.size) {
            throw GradleException(
                "Invalid -P$WASM_TEST_SHARDS_PROPERTY=$requestedShards: exceeds discovered top-level suite count (${discoveredSuites.size}).",
            )
        }

        val historyFile = historyTimingFile.get().asFile
        val historicalOuterTimings = loadHistoricalSuiteOuterTimings(historyFile)
        val shardPlans = partitionSuitesIntoShards(
            suites = discoveredSuites,
            shardCount = requestedShards,
            historicalOuterTimingsMs = historicalOuterTimings,
        )

        val workRoot = shardWorkDir.get().asFile.canonicalFile
        Files.createDirectories(workRoot.toPath())
        cleanStaleShardWorkDirectories(workRoot)

        val aggregatedXmlDir = junitXmlOutputDir.get().asFile.canonicalFile
        cleanDirectoryContents(aggregatedXmlDir)
        Files.createDirectories(aggregatedXmlDir.toPath())

        val runId = "wasm-shards-${System.currentTimeMillis()}-${UUID.randomUUID().toString().substring(0, 8)}"
        val injectTargets = parseInjectDuplicateExecuteTargets(
            rawSpec = injectDuplicateExecuteSpec.get(),
            shardCount = requestedShards,
        )
        val extraEnv = forwardedTestBalloonEnvVars.get().filterValues { it.isNotBlank() }

        val preparedShards = shardPlans.map { plan ->
            prepareShardDirectory(
                runId = runId,
                shardCount = requestedShards,
                plan = plan,
                workRoot = workRoot,
                npmProjectDir = npmDir,
                compiledOutputDir = compiledDir,
                testEntryFile = entryFile,
                npmNodeModulesDir = projectNodeModules,
                npmToolingNodeModulesDir = toolingNodeModules,
                shardReporterScript = reporterFile,
                moduleConfig = moduleConfig,
                forwardedTestBalloonEnv = extraEnv,
                injectDuplicateExecute = plan.shardId in injectTargets,
            )
        }

        logger.lifecycle(
            "Starting {} with {} isolated Karma shard(s) over {} top-level suites (runId={}, weighting={}).",
            WASM_SHARDED_TEST_TASK_NAME,
            requestedShards,
            discoveredSuites.size,
            runId,
            if (historicalOuterTimings.isEmpty()) "leaf_count" else "history_outer_ms+leaf_count_fallback",
        )

        val wallStartNanos = System.nanoTime()
        val executions = executeShardsConcurrently(
            nodeExecutable = nodeExe,
            karmaBin = karmaBin,
            workingDir = npmDir,
            npmNodeModulesDir = projectNodeModules,
            npmToolingNodeModulesDir = toolingNodeModules,
            runId = runId,
            preparedShards = preparedShards,
        )
        val wallDurationMs = (System.nanoTime() - wallStartNanos) / 1_000_000L

        val validation = validateAndAggregateShards(
            runId = runId,
            requestedShards = requestedShards,
            discoveredSuites = discoveredSuites,
            executions = executions,
            aggregatedXmlDir = aggregatedXmlDir,
            wallDurationMs = wallDurationMs,
        )

        persistHistoricalSuiteOuterTimings(
            historyFile = historyFile,
            observedSuiteOuterMs = validation.observedOuterMsByFqn,
        )
        writeRunSummaryJson(
            summaryFile = workRoot.resolve("run-summary.json"),
            runId = runId,
            requestedShards = requestedShards,
            validation = validation,
            wallDurationMs = wallDurationMs,
        )

        logger.lifecycle(
            "Completed {} ({} shard(s), {} suites, {} leaf cases): wall={}ms, lowerBound={}ms " +
                "(T_fixed={}ms, max_suite={}ms [{}], total_assignable={}ms / {} = {}ms), " +
                "overlapPeak(run={}, spec={}, proc={}).",
            WASM_SHARDED_TEST_TASK_NAME,
            requestedShards,
            discoveredSuites.size,
            validation.totalExecutedCases,
            wallDurationMs,
            validation.theoreticalLowerBoundMs,
            validation.estimatedFixedOverheadMs,
            validation.maxSuiteOuterMs,
            validation.maxSuiteName,
            validation.totalAssignableOuterMs,
            requestedShards,
            validation.totalAssignableOuterMs / requestedShards,
            validation.runOverlapPeak,
            validation.specOverlapPeak,
            validation.processOverlapPeak,
        )
    }
}

internal data class DiscoveredWasmSuite(
    val fqn: String,
    val propertyName: String,
    val displayName: String,
    val estimatedLeafCount: Int,
    val sourceRelPath: String,
) {
    val expectedClassnamePrefix: String
        get() = "$ROOT_NODE_NAME.${displayName.replace(' ', '.')}"
}

internal data class WasmShardPlan(
    val shardId: Int,
    val suites: List<DiscoveredWasmSuite>,
    val totalWeight: Long,
    val includePatterns: String,
)

private data class PreparedWasmShard(
    val plan: WasmShardPlan,
    val shardDir: File,
    val karmaConfigFile: File,
    val xmlOutputDir: File,
    val summaryFile: File,
    val logFile: File,
    val injectDuplicateExecute: Boolean,
)

private data class ShardProcessExecution(
    val shard: PreparedWasmShard,
    val exitCode: Int,
    val timedOut: Boolean,
    val processStartMs: Long,
    val processEndMs: Long,
)

private data class ParsedShardViolation(
    val code: String,
    val message: String,
    val attempt: Int,
)

private data class ParsedShardSuite(
    val classname: String,
    val shortName: String,
    val caseCount: Int,
    val failedCount: Int,
    val skippedCount: Int,
    val outerDurationMs: Long,
    val firstOuterStartMs: Long,
    val lastOuterEndMs: Long,
    val xmlFile: String?,
)

private data class ParsedShardCase(
    val classname: String,
    val name: String,
    val success: Boolean,
    val skipped: Boolean,
    val attempt: Int,
)

private data class ParsedShardSummary(
    val runId: String,
    val shardId: Int,
    val passed: Boolean,
    val gatePassed: Boolean,
    val runStartMs: Long,
    val runEndMs: Long,
    val runDurationMs: Long,
    val firstSpecOuterStartMs: Long?,
    val lastSpecOuterEndMs: Long?,
    val attempts: Int,
    val browserRegisterCount: Int,
    val browserStartCount: Int,
    val runCompleteSeen: Boolean,
    val disconnected: Boolean,
    val runError: Boolean,
    val executedCount: Int,
    val failedCount: Int,
    val skippedCount: Int,
    val violations: List<ParsedShardViolation>,
    val browserErrors: List<String>,
    val suites: List<ParsedShardSuite>,
    val cases: List<ParsedShardCase>,
)

private data class AggregatedShardValidation(
    val totalExecutedCases: Int,
    val runOverlapPeak: Int,
    val specOverlapPeak: Int,
    val processOverlapPeak: Int,
    val estimatedFixedOverheadMs: Long,
    val totalAssignableOuterMs: Long,
    val maxSuiteOuterMs: Long,
    val maxSuiteName: String,
    val theoreticalLowerBoundMs: Long,
    val observedOuterMsByFqn: Map<String, Long>,
    val shardMetrics: List<ShardMetricSnapshot>,
)

private data class ShardMetricSnapshot(
    val shardId: Int,
    val suiteCount: Int,
    val caseCount: Int,
    val processStartMs: Long,
    val processEndMs: Long,
    val runStartMs: Long,
    val runEndMs: Long,
    val runDurationMs: Long,
    val firstSpecOuterStartMs: Long?,
    val lastSpecOuterEndMs: Long?,
)

internal fun suiteSelectorPattern(suiteFqn: String): String {
    require(suiteFqn.isNotEmpty()) { "Suite FQN must not be empty" }
    val pattern = if (TestBalloonSelectors.definesCustomSeparator(suiteFqn.first())) {
        "|$suiteFqn|*"
    } else {
        "$suiteFqn|*"
    }
    TestBalloonSelectors.validateSinglePattern(pattern, source = "Wasm shard selector for $suiteFqn")
    return pattern
}

internal fun discoverTopLevelWasmSuites(sourceFiles: Collection<File>): List<DiscoveredWasmSuite> {
    val sortedFiles = sourceFiles
        .filter { it.isFile && it.extension == "kt" }
        .distinctBy { it.canonicalPath }
        .sortedBy { it.invariantSeparatorsPath }

    val discovered = mutableListOf<DiscoveredWasmSuite>()
    val seenFqns = LinkedHashMap<String, String>()

    for (file in sortedFiles) {
        val rawSource = file.readText(StandardCharsets.UTF_8)
        val fileSuites = parseTopLevelSuitesFromKotlinSource(rawSource, file.invariantSeparatorsPath)
        for (suite in fileSuites) {
            val previous = seenFqns.put(suite.fqn, suite.sourceRelPath)
            if (previous != null) {
                throw GradleException(
                    "Duplicate top-level testSuite FQN '${suite.fqn}' discovered in '$previous' and '${suite.sourceRelPath}'.",
                )
            }
            discovered.add(suite)
        }
    }

    return discovered.sortedBy { it.fqn }
}

private val PACKAGE_DECL_REGEX: Regex =
    Regex("""^\s*package\s+([A-Za-z_][A-Za-z0-9_.]*)""", RegexOption.MULTILINE)

private val TOP_LEVEL_SUITE_REGEX: Regex =
    Regex("""(?:^|\n)\s*(?:(?:public|internal|private)\s+)?val\s+([A-Za-z_][A-Za-z0-9_]*)\s+by\s+testSuite\b""")

private val LEAF_CALL_REGEX: Regex =
    Regex("""\b(?:test|propertySuite|stateMachineSuite)\s*\(""")

private val EXPLICIT_NAMED_SUITE_ARG_REGEX: Regex =
    Regex("""\bname\s*=\s*"((?:\\.|[^"\\])*)"|\A\s*"((?:\\.|[^"\\])*)"(?:\s*,|\s*\z)""")

private fun parseTopLevelSuitesFromKotlinSource(
    rawSource: String,
    sourcePath: String,
): List<DiscoveredWasmSuite> {
    val sanitized = maskKotlinCommentsAndStrings(rawSource)
    val packageName = PACKAGE_DECL_REGEX.find(sanitized)?.groupValues?.get(1).orEmpty()
    val braceDepths = computeBraceDepthBeforeEachChar(sanitized)
    val results = mutableListOf<DiscoveredWasmSuite>()

    for (match in TOP_LEVEL_SUITE_REGEX.findAll(sanitized)) {
        val valTokenOffset = sanitized.indexOf("val", match.range.first)
        if (valTokenOffset < 0 || braceDepths[valTokenOffset] != 0) continue

        val propName = match.groupValues[1]
        var cursor = skipWhitespace(sanitized, match.range.last + 1)
        var displayName = propName

        if (cursor < sanitized.length && sanitized[cursor] == '(') {
            val argsClose = findMatchingDelimiter(sanitized, cursor, '(', ')')
            if (argsClose > cursor) {
                val rawArgs = rawSource.substring(cursor + 1, argsClose)
                val customNameMatch = EXPLICIT_NAMED_SUITE_ARG_REGEX.find(rawArgs)
                val rawCustomName = customNameMatch?.groupValues?.get(1)?.ifEmpty { customNameMatch.groupValues[2] }
                if (!rawCustomName.isNullOrBlank()) {
                    displayName = unescapeKotlinStringLiteral(rawCustomName)
                }
                cursor = skipWhitespace(sanitized, argsClose + 1)
            }
        }

        val estimatedLeaves = if (cursor < sanitized.length && sanitized[cursor] == '{') {
            val bodyClose = findMatchingDelimiter(sanitized, cursor, '{', '}')
            if (bodyClose > cursor) {
                val body = sanitized.substring(cursor + 1, bodyClose)
                LEAF_CALL_REGEX.findAll(body).count().coerceAtLeast(1)
            } else {
                1
            }
        } else {
            1
        }

        val fqn = if (packageName.isEmpty()) propName else "$packageName.$propName"
        results.add(
            DiscoveredWasmSuite(
                fqn = fqn,
                propertyName = propName,
                displayName = displayName,
                estimatedLeafCount = estimatedLeaves,
                sourceRelPath = sourcePath,
            ),
        )
    }

    return results
}

private fun maskKotlinCommentsAndStrings(source: String): String {
    val out = StringBuilder(source.length)
    var i = 0
    val n = source.length
    while (i < n) {
        val c = source[i]
        when {
            c == '/' && i + 1 < n && source[i + 1] == '/' -> {
                out.append(' ').append(' ')
                i += 2
                while (i < n && source[i] != '\n') {
                    out.append(' ')
                    i += 1
                }
            }
            c == '/' && i + 1 < n && source[i + 1] == '*' -> {
                var depth = 1
                out.append(' ').append(' ')
                i += 2
                while (i < n && depth > 0) {
                    when {
                        source[i] == '/' && i + 1 < n && source[i + 1] == '*' -> {
                            depth += 1
                            out.append(' ').append(' ')
                            i += 2
                        }
                        source[i] == '*' && i + 1 < n && source[i + 1] == '/' -> {
                            depth -= 1
                            out.append(' ').append(' ')
                            i += 2
                        }
                        source[i] == '\n' -> {
                            out.append('\n')
                            i += 1
                        }
                        else -> {
                            out.append(' ')
                            i += 1
                        }
                    }
                }
            }
            c == '"' && i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"' -> {
                out.append("   ")
                i += 3
                while (i < n) {
                    if (source[i] == '"' && i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"') {
                        out.append("   ")
                        i += 3
                        break
                    }
                    out.append(if (source[i] == '\n') '\n' else ' ')
                    i += 1
                }
            }
            c == '"' -> {
                out.append(' ')
                i += 1
                while (i < n) {
                    val ch = source[i]
                    if (ch == '\\' && i + 1 < n) {
                        out.append(' ').append(if (source[i + 1] == '\n') '\n' else ' ')
                        i += 2
                    } else if (ch == '"') {
                        out.append(' ')
                        i += 1
                        break
                    } else {
                        out.append(if (ch == '\n') '\n' else ' ')
                        i += 1
                    }
                }
            }
            c == '\'' -> {
                out.append(' ')
                i += 1
                while (i < n) {
                    val ch = source[i]
                    if (ch == '\\' && i + 1 < n) {
                        out.append(' ').append(' ')
                        i += 2
                    } else if (ch == '\'') {
                        out.append(' ')
                        i += 1
                        break
                    } else {
                        out.append(if (ch == '\n') '\n' else ' ')
                        i += 1
                    }
                }
            }
            else -> {
                out.append(c)
                i += 1
            }
        }
    }
    return out.toString()
}

private fun computeBraceDepthBeforeEachChar(sanitized: String): IntArray {
    val depths = IntArray(sanitized.length)
    var depth = 0
    for (i in sanitized.indices) {
        depths[i] = depth
        when (sanitized[i]) {
            '{' -> depth += 1
            '}' -> depth = max(0, depth - 1)
        }
    }
    return depths
}

private fun skipWhitespace(text: String, startIndex: Int): Int {
    var idx = startIndex
    while (idx < text.length && text[idx].isWhitespace()) {
        idx += 1
    }
    return idx
}

private fun findMatchingDelimiter(text: String, openIndex: Int, openChar: Char, closeChar: Char): Int {
    var depth = 0
    for (i in openIndex until text.length) {
        when (text[i]) {
            openChar -> depth += 1
            closeChar -> {
                depth -= 1
                if (depth == 0) return i
            }
        }
    }
    return -1
}

private fun unescapeKotlinStringLiteral(raw: String): String {
    val sb = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        if (c == '\\' && i + 1 < raw.length) {
            when (val next = raw[i + 1]) {
                'n' -> sb.append('\n')
                'r' -> sb.append('\r')
                't' -> sb.append('\t')
                '"' -> sb.append('"')
                '\\' -> sb.append('\\')
                else -> sb.append(next)
            }
            i += 2
        } else {
            sb.append(c)
            i += 1
        }
    }
    return sb.toString()
}

internal fun partitionSuitesIntoShards(
    suites: List<DiscoveredWasmSuite>,
    shardCount: Int,
    historicalOuterTimingsMs: Map<String, Long> = emptyMap(),
): List<WasmShardPlan> {
    require(shardCount >= 1) { "shardCount must be >= 1, got $shardCount" }
    require(suites.size >= shardCount) {
        "Cannot partition ${suites.size} suites across $shardCount shards"
    }

    val weightedSuites = suites
        .map { suite ->
            val histMs = historicalOuterTimingsMs[suite.fqn]
                ?: historicalOuterTimingsMs[suite.displayName]
            val weight = if (histMs != null && histMs > 0L) {
                histMs
            } else {
                suite.estimatedLeafCount.toLong().coerceAtLeast(1L)
            }
            suite to weight
        }
        .sortedWith(compareByDescending<Pair<DiscoveredWasmSuite, Long>> { it.second }.thenBy { it.first.fqn })

    class MutableBucket(val shardId: Int) {
        var totalWeight: Long = 0L
        val assigned: MutableList<DiscoveredWasmSuite> = mutableListOf()
    }

    val buckets = List(shardCount) { idx -> MutableBucket(idx + 1) }
    for ((suite, weight) in weightedSuites) {
        val target = buckets.minWith(
            compareBy<MutableBucket> { it.totalWeight }
                .thenBy { it.assigned.size }
                .thenBy { it.shardId },
        )
        target.assigned.add(suite)
        target.totalWeight += weight
    }

    val plans = buckets.map { bucket ->
        require(bucket.assigned.isNotEmpty()) {
            "Shard ${bucket.shardId} received 0 suites during partitioning"
        }
        val orderedSuites = bucket.assigned.sortedBy { it.fqn }
        val patterns = TestBalloonSelectors.joinPatterns(orderedSuites.map { suiteSelectorPattern(it.fqn) })
        WasmShardPlan(
            shardId = bucket.shardId,
            suites = orderedSuites,
            totalWeight = bucket.totalWeight,
            includePatterns = patterns,
        )
    }

    val assignedFqns = plans.flatMap { it.suites }.map { it.fqn }
    require(assignedFqns.size == suites.size && assignedFqns.toSet() == suites.map { it.fqn }.toSet()) {
        "Shard partitioning invariant violated: assigned suites do not match discovered suites."
    }

    return plans
}

private fun prepareShardDirectory(
    runId: String,
    shardCount: Int,
    plan: WasmShardPlan,
    workRoot: File,
    npmProjectDir: File,
    compiledOutputDir: File,
    testEntryFile: File,
    npmNodeModulesDir: File,
    npmToolingNodeModulesDir: File,
    shardReporterScript: File,
    moduleConfig: String,
    forwardedTestBalloonEnv: Map<String, String>,
    injectDuplicateExecute: Boolean,
): PreparedWasmShard {
    val shardDir = workRoot.resolve("shard-${plan.shardId}")
    val staticDir = shardDir.resolve("static")
    val webpackOutDir = shardDir.resolve("webpack-out/_karma_webpack_shard_${plan.shardId}")
    val chromeProfileDir = shardDir.resolve("chrome-profile")
    val xmlOutputDir = shardDir.resolve("junit-xml")
    val summaryFile = shardDir.resolve("shard-summary.json")
    val logFile = shardDir.resolve("karma.log")

    Files.createDirectories(staticDir.toPath())
    Files.createDirectories(webpackOutDir.toPath())
    Files.createDirectories(chromeProfileDir.toPath())
    Files.createDirectories(xmlOutputDir.toPath())

    val loadMjsFile = staticDir.resolve("load.mjs")
    val relativeImportPath = computeRelativePosixImport(staticDir.toPath(), testEntryFile.toPath())
    val loadMjsContent = buildString {
        appendLine("import * as exports from ${jsString(relativeImportPath)};")
        appendLine("try {")
        appendLine("    const startUnitTests = \"startUnitTests\";")
        appendLine("    exports[startUnitTests]?.();")
        appendLine("    window.__karma__.loaded();")
        appendLine("} catch (e) {")
        appendLine("    window.__karma__.error(\"Problem with loading\", void 0, void 0, void 0, e);")
        appendLine("}")
    }
    loadMjsFile.writeText(loadMjsContent, StandardCharsets.UTF_8)

    val karmaConfigFile = shardDir.resolve("karma.conf.js")
    val karmaConfigContent = generateShardKarmaConfigJs(
        runId = runId,
        shardCount = shardCount,
        plan = plan,
        npmProjectDir = npmProjectDir,
        compiledOutputDir = compiledOutputDir,
        loadMjsFile = loadMjsFile,
        webpackOutDir = webpackOutDir,
        chromeProfileDir = chromeProfileDir,
        xmlOutputDir = xmlOutputDir,
        summaryFile = summaryFile,
        npmNodeModulesDir = npmNodeModulesDir,
        npmToolingNodeModulesDir = npmToolingNodeModulesDir,
        shardReporterScript = shardReporterScript,
        moduleConfig = moduleConfig,
        forwardedTestBalloonEnv = forwardedTestBalloonEnv,
        injectDuplicateExecute = injectDuplicateExecute,
    )
    karmaConfigFile.writeText(karmaConfigContent, StandardCharsets.UTF_8)

    return PreparedWasmShard(
        plan = plan,
        shardDir = shardDir,
        karmaConfigFile = karmaConfigFile,
        xmlOutputDir = xmlOutputDir,
        summaryFile = summaryFile,
        logFile = logFile,
        injectDuplicateExecute = injectDuplicateExecute,
    )
}

private fun computeRelativePosixImport(fromDir: Path, targetFile: Path): String {
    val rel = fromDir.toAbsolutePath().normalize()
        .relativize(targetFile.toAbsolutePath().normalize())
        .toString()
        .replace('\\', '/')
    return if (rel.startsWith("./") || rel.startsWith("../")) rel else "./$rel"
}

private fun generateShardKarmaConfigJs(
    runId: String,
    shardCount: Int,
    plan: WasmShardPlan,
    npmProjectDir: File,
    compiledOutputDir: File,
    loadMjsFile: File,
    webpackOutDir: File,
    chromeProfileDir: File,
    xmlOutputDir: File,
    summaryFile: File,
    npmNodeModulesDir: File,
    npmToolingNodeModulesDir: File,
    shardReporterScript: File,
    moduleConfig: String,
    forwardedTestBalloonEnv: Map<String, String>,
    injectDuplicateExecute: Boolean,
): String {
    val helpersDistDir = npmToolingNodeModulesDir.resolve("kotlin-web-helpers/dist")
    val runnerJs = helpersDistDir.resolve("kotlin-test-karma-runner.js")
    val contextHtml = helpersDistDir.resolve("static/context.html")
    val debugHtml = helpersDistDir.resolve("static/debug.html")
    val webpackOutputPlugin = helpersDistDir.resolve("karma-webpack-output")
    val webpack5Debug = helpersDistDir.resolve("webpack-5-debug")
    val webpackModule = npmToolingNodeModulesDir.resolve("webpack")

    val clientEnvEntries = LinkedHashMap<String, String>()
    clientEnvEntries.putAll(forwardedTestBalloonEnv)
    clientEnvEntries["TESTBALLOON_INCLUDE_PATTERNS"] = plan.includePatterns

    val composeResourcesDir = compiledOutputDir.resolve("composeResources")
    val composeResourcesBaseRel = runCatching {
        val rel = npmProjectDir.toPath().toAbsolutePath().normalize()
            .relativize(composeResourcesDir.toPath().toAbsolutePath().normalize())
            .toString()
            .replace('\\', '/')
        if (rel.startsWith("..") || Path.of(rel).isAbsolute) null else rel
    }.getOrNull()

    val composeResourcesProxyTarget = if (composeResourcesBaseRel != null) {
        "/base/$composeResourcesBaseRel/"
    } else {
        "/absolute${composeResourcesDir.invariantSeparatorsPath}/"
    }

    val expectedSuitesJson = plan.suites.joinToString(", ") { jsString(it.fqn) }
    val clientEnvJson = clientEnvEntries.entries.joinToString(",\n            ") { (k, v) ->
        "${jsString(k)}: ${jsString(v)}"
    }

    return """
        |"use strict";
        |
        |const fs = require("fs");
        |const path = require("path");
        |
        |module.exports = function (config) {
        |    const webpack = require(${jsString(webpackModule.absolutePath)});
        |    const PatchSourceMapSource = require(${jsString(webpack5Debug.absolutePath)});
        |    const webpackOutDir = ${jsString(webpackOutDir.absolutePath)};
        |    fs.mkdirSync(webpackOutDir, { recursive: true });
        |
        |    const runnerFile = ${jsString(runnerJs.absolutePath)};
        |    const loadMjsFile = ${jsString(loadMjsFile.absolutePath)};
        |
        |    config.set({
        |        singleRun: true,
        |        autoWatch: false,
        |        basePath: ${jsString(npmProjectDir.absolutePath)},
        |        port: 0,
        |        retryLimit: 0,
        |        browserDisconnectTolerance: 0,
        |        browserNoActivityTimeout: 180000,
        |        failOnFailingTestSuite: true,
        |        failOnEmptyTestSuite: true,
        |        files: [
        |            runnerFile,
        |            loadMjsFile,
        |        ],
        |        frameworks: [
        |            "webpack-output",
        |            "mocha",
        |            "webpack",
        |        ],
        |        client: {
        |            args: [],
        |            env: {
        |                $clientEnvJson
        |            },
        |        },
        |        browsers: ["KodexShardChromeHeadless"],
        |        customLaunchers: {
        |            KodexShardChromeHeadless: {
        |                base: "Chrome",
        |                chromeDataDir: ${jsString(chromeProfileDir.absolutePath)},
        |                flags: [
        |                    "--headless",
        |                    "--disable-dev-shm-usage",
        |                    "--remote-debugging-port=0",
        |                    "--use-gl=angle",
        |                    "--use-angle=swiftshader",
        |                    "--enable-unsafe-swiftshader",
        |                ],
        |            },
        |        },
        |        customContextFile: ${jsString(contextHtml.absolutePath)},
        |        customDebugFile: ${jsString(debugHtml.absolutePath)},
        |        reporters: ["kodex-shard-junit"],
        |        kodexShardReporter: {
        |            runId: ${jsString(runId)},
        |            shardId: ${plan.shardId},
        |            shardCount: $shardCount,
        |            rootNodeName: ${jsString(ROOT_NODE_NAME)},
        |            outputDir: ${jsString(xmlOutputDir.absolutePath)},
        |            summaryFile: ${jsString(summaryFile.absolutePath)},
        |            expectedSuites: [$expectedSuitesJson],
        |            injectDuplicateExecute: $injectDuplicateExecute,
        |        },
        |        preprocessors: {
        |            [runnerFile]: ["webpack", "sourcemap"],
        |            [loadMjsFile]: ["webpack", "sourcemap"],
        |        },
        |        proxies: {},
        |        webpackCopy: [],
        |        webpack: {
        |            mode: "development",
        |            output: {
        |                path: webpackOutDir,
        |            },
        |            resolve: {
        |                modules: [
        |                    ${jsString(npmNodeModulesDir.absolutePath)},
        |                    ${jsString(npmToolingNodeModulesDir.absolutePath)},
        |                    "node_modules",
        |                ],
        |            },
        |            resolveLoader: {
        |                modules: [
        |                    ${jsString(npmToolingNodeModulesDir.absolutePath)},
        |                    ${jsString(npmNodeModulesDir.absolutePath)},
        |                    "node_modules",
        |                ],
        |            },
        |            module: {
        |                rules: [
        |                    {
        |                        test: /\.m?js$/,
        |                        use: ["source-map-loader"],
        |                        enforce: "pre",
        |                    },
        |                ],
        |            },
        |            devtool: false,
        |            ignoreWarnings: [
        |                /Failed to parse source map/,
        |                /Accessing import\.meta directly is unsupported \(only property access or destructuring is supported\)/,
        |            ],
        |            plugins: [
        |                new webpack.DefinePlugin({
        |                    "typeof process": JSON.stringify("undefined"),
        |                    "typeof Deno": JSON.stringify("undefined"),
        |                    "typeof d8": JSON.stringify("undefined"),
        |                    "typeof inIon": JSON.stringify("undefined"),
        |                    "typeof jscOptions": JSON.stringify("undefined"),
        |                }),
        |                new PatchSourceMapSource(),
        |                new webpack.SourceMapDevToolPlugin({
        |                    moduleFilenameTemplate: "[absolute-resource-path]",
        |                }),
        |            ],
        |            experiments: {
        |                topLevelAwait: true,
        |            },
        |            stats: {
        |                warnings: false,
        |                errors: true,
        |            },
        |        },
        |    });
        |
        |    config.plugins = config.plugins || ["karma-*"];
        |    config.plugins.push(require(${jsString(webpackOutputPlugin.absolutePath)}));
        |    config.plugins.push(require(${jsString(shardReporterScript.absolutePath)}));
        |
        |    const composeResourcesDir = ${jsString(composeResourcesDir.absolutePath)};
        |    if (fs.existsSync(composeResourcesDir)) {
        |        config.files.push({
        |            pattern: path.join(composeResourcesDir, "**", "*"),
        |            watched: false,
        |            included: false,
        |            served: true,
        |        });
        |        config.proxies = Object.assign({}, config.proxies || {}, {
        |            "/composeResources/": ${jsString(composeResourcesProxyTarget)},
        |        });
        |    }
        |
        |    ${moduleConfig.replace("\n", "\n        |    ")}
        |
        |    function loadWebpackAsModules(configuration) {
        |        const controller = configuration.__karmaWebpackController;
        |        const posixOutputPath = controller.outputPath.replace(/\\/g, "/");
        |        controller.webpackOptions.output.publicPath = `/absolute${'$'}{posixOutputPath}/`;
        |        const commonsPattern = path.join(controller.outputPath, "commons.js");
        |        const runtimePattern = path.join(controller.outputPath, "runtime.js");
        |        for (const file of configuration.files) {
        |            const preprocessors = configuration.preprocessors[file.pattern] || [];
        |            if (
        |                preprocessors.includes("webpack") ||
        |                file.pattern === commonsPattern ||
        |                file.pattern === runtimePattern ||
        |                /[/\\]_karma_webpack_[^/\\]+[/\\](commons|runtime)\.js$/.test(file.pattern)
        |            ) {
        |                file.type = "module";
        |            }
        |        }
        |    }
        |    loadWebpackAsModules.${'$'}inject = ["config"];
        |    config.plugins.push({
        |        "framework:kodex-wasm-es-modules": ["factory", loadWebpackAsModules],
        |    });
        |    config.frameworks.push("kodex-wasm-es-modules");
        |};
    """.trimMargin() + "\n"
}

private fun executeShardsConcurrently(
    nodeExecutable: String,
    karmaBin: File,
    workingDir: File,
    npmNodeModulesDir: File,
    npmToolingNodeModulesDir: File,
    runId: String,
    preparedShards: List<PreparedWasmShard>,
): List<ShardProcessExecution> {
    val activeProcesses = CopyOnWriteArrayList<Process>()
    val executor = Executors.newFixedThreadPool(preparedShards.size)
    val nodePathValue = listOf(
        npmNodeModulesDir.absolutePath,
        npmToolingNodeModulesDir.absolutePath,
    ).joinToString(File.pathSeparator)

    try {
        val futures = preparedShards.map { shard ->
            executor.submit(
                Callable {
                    val processBuilder = ProcessBuilder(
                        nodeExecutable,
                        karmaBin.absolutePath,
                        "start",
                        shard.karmaConfigFile.absolutePath,
                    )
                    processBuilder.directory(workingDir)
                    processBuilder.redirectErrorStream(true)
                    processBuilder.redirectOutput(shard.logFile)

                    val env = processBuilder.environment()
                    env.remove(KODEX_TB_PROJECT_REL_PATH_ENV)
                    for (disallowed in DISALLOWED_SHARD_FILTER_ENV_NAMES) {
                        env.remove(disallowed)
                    }
                    env.remove(SHARD_INJECT_DUPLICATE_EXECUTE_ENV)
                    env["NODE_PATH"] = nodePathValue
                    env["KOTLIN_TOOLING_DIR"] = npmToolingNodeModulesDir.absolutePath
                    env["KODEX_SHARD_RUN_ID"] = runId
                    env["KODEX_SHARD_ID"] = shard.plan.shardId.toString()
                    if (shard.injectDuplicateExecute) {
                        env[SHARD_INJECT_DUPLICATE_EXECUTE_ENV] = "1"
                    }

                    val startMs = System.currentTimeMillis()
                    val process = processBuilder.start()
                    activeProcesses.add(process)
                    try {
                        val completed = process.waitFor(SHARD_PROCESS_TIMEOUT_MINUTES, TimeUnit.MINUTES)
                        if (!completed) {
                            process.destroyForcibly()
                            process.waitFor(10, TimeUnit.SECONDS)
                            ShardProcessExecution(
                                shard = shard,
                                exitCode = -1,
                                timedOut = true,
                                processStartMs = startMs,
                                processEndMs = System.currentTimeMillis(),
                            )
                        } else {
                            ShardProcessExecution(
                                shard = shard,
                                exitCode = process.exitValue(),
                                timedOut = false,
                                processStartMs = startMs,
                                processEndMs = System.currentTimeMillis(),
                            )
                        }
                    } finally {
                        activeProcesses.remove(process)
                    }
                },
            )
        }

        return futures.map { it.get() }.sortedBy { it.shard.plan.shardId }
    } finally {
        for (process in activeProcesses) {
            runCatching {
                if (process.isAlive) {
                    process.destroyForcibly()
                }
            }
        }
        executor.shutdownNow()
    }
}

private fun validateAndAggregateShards(
    runId: String,
    requestedShards: Int,
    discoveredSuites: List<DiscoveredWasmSuite>,
    executions: List<ShardProcessExecution>,
    aggregatedXmlDir: File,
    wallDurationMs: Long,
): AggregatedShardValidation {
    val problems = mutableListOf<String>()
    val parsedByShard = LinkedHashMap<Int, ParsedShardSummary>()
    val seenLeafCases = LinkedHashMap<Pair<String, String>, Int>()
    val observedOuterMsByFqn = LinkedHashMap<String, Long>()
    val allSuiteOuterDurations = mutableListOf<Pair<String, Long>>()
    val shardMetrics = mutableListOf<ShardMetricSnapshot>()

    for (execution in executions) {
        val shardId = execution.shard.plan.shardId
        val plan = execution.shard.plan
        val summaryFile = execution.shard.summaryFile

        if (execution.timedOut) {
            problems.add(
                "shard-$shardId timed out after $SHARD_PROCESS_TIMEOUT_MINUTES minutes.${readLogTail(execution.shard.logFile)}",
            )
        }

        val summary = if (summaryFile.isFile) {
            runCatching { parseShardSummaryJson(summaryFile.readText(StandardCharsets.UTF_8)) }
                .onFailure { err ->
                    problems.add("shard-$shardId wrote invalid summary JSON (${summaryFile.absolutePath}): ${err.message}")
                }
                .getOrNull()
        } else {
            problems.add(
                "shard-$shardId exited with code ${execution.exitCode} without writing ${summaryFile.name}.${readLogTail(execution.shard.logFile)}",
            )
            null
        }

        if (execution.exitCode != 0) {
            val violationDetail = summary?.violations
                ?.takeIf { it.isNotEmpty() }
                ?.joinToString("; ") { "${it.code}(attempt=${it.attempt}): ${it.message}" }
            val browserErrorDetail = summary?.browserErrors
                ?.takeIf { it.isNotEmpty() }
                ?.joinToString("; ")
            val detailParts = listOfNotNull(
                violationDetail?.let { "violations=[$it]" },
                browserErrorDetail?.let { "browserErrors=[$it]" },
            ).joinToString(", ")
            val suffix = if (detailParts.isNotEmpty()) " ($detailParts)" else ""
            problems.add(
                "shard-$shardId Karma process failed with exitCode=${execution.exitCode}$suffix.${readLogTail(execution.shard.logFile)}",
            )
        }

        if (summary == null) continue
        parsedByShard[shardId] = summary

        if (summary.runId != runId || summary.shardId != shardId) {
            problems.add(
                "shard-$shardId summary identity mismatch: expected (runId=$runId, shardId=$shardId), got (runId=${summary.runId}, shardId=${summary.shardId})",
            )
        }
        if (summary.attempts != 1) {
            problems.add("shard-$shardId expected attempts=1, got attempts=${summary.attempts}")
        }
        if (summary.browserRegisterCount != 1) {
            problems.add("shard-$shardId expected browserRegisterCount=1, got ${summary.browserRegisterCount}")
        }
        if (summary.browserStartCount != 1) {
            problems.add("shard-$shardId expected browserStartCount=1, got ${summary.browserStartCount}")
        }
        if (summary.violations.isNotEmpty()) {
            for (violation in summary.violations) {
                problems.add("shard-$shardId violation ${violation.code} (attempt=${violation.attempt}): ${violation.message}")
            }
        }
        if (summary.browserErrors.isNotEmpty()) {
            problems.add("shard-$shardId reported ${summary.browserErrors.size} browser error(s): ${summary.browserErrors.joinToString("; ")}")
        }
        if (!summary.runCompleteSeen || summary.disconnected || summary.runError) {
            problems.add(
                "shard-$shardId incomplete/abnormal Karma run (runCompleteSeen=${summary.runCompleteSeen}, disconnected=${summary.disconnected}, runError=${summary.runError})",
            )
        }
        if (!summary.passed || !summary.gatePassed || summary.failedCount > 0 || summary.skippedCount > 0) {
            val failingCases = summary.cases
                .filter { !it.success || it.skipped }
                .take(10)
                .joinToString(", ") { "${it.classname} :: ${it.name}" }
            problems.add(
                "shard-$shardId did not pass cleanly (passed=${summary.passed}, gatePassed=${summary.gatePassed}, failed=${summary.failedCount}, skipped=${summary.skippedCount}" +
                    (if (failingCases.isNotEmpty()) ", cases=[$failingCases]" else "") + ")",
            )
        }
        if (summary.executedCount <= 0) {
            problems.add("shard-$shardId executed 0 test cases")
        }

        val executedClassnames = summary.suites.map { it.classname }.toSet()
        for (assignedSuite in plan.suites) {
            val expectedPrefix = assignedSuite.expectedClassnamePrefix
            val matchingExecutedSuites = summary.suites.filter { executed ->
                executed.classname == expectedPrefix || executed.classname.startsWith("$expectedPrefix.")
            }
            if (matchingExecutedSuites.isEmpty()) {
                problems.add(
                    "shard-$shardId missed assigned suite '${assignedSuite.fqn}' (expected classname '$expectedPrefix')",
                )
            } else {
                val outerMs = matchingExecutedSuites.sumOf { it.outerDurationMs }
                observedOuterMsByFqn[assignedSuite.fqn] = outerMs
                allSuiteOuterDurations.add(assignedSuite.fqn to outerMs)
            }
        }
        for (classname in executedClassnames) {
            val matchedAssigned = plan.suites.any { assignedSuite ->
                val expectedPrefix = assignedSuite.expectedClassnamePrefix
                classname == expectedPrefix || classname.startsWith("$expectedPrefix.")
            }
            if (!matchedAssigned) {
                problems.add(
                    "shard-$shardId executed unexpected unassigned suite classname '$classname'",
                )
            }
        }

        for (leaf in summary.cases) {
            val key = leaf.classname to leaf.name
            val priorShard = seenLeafCases.put(key, shardId)
            if (priorShard != null) {
                problems.add(
                    "Duplicate leaf testcase '${leaf.classname}\t${leaf.name}' executed in both shard-$priorShard and shard-$shardId",
                )
            }
        }

        val shardXmlFiles = execution.shard.xmlOutputDir
            .listFiles { f -> f.isFile && f.name.startsWith("TEST-") && f.name.endsWith(".xml") }
            ?.sortedBy { it.name }
            .orEmpty()
        if (shardXmlFiles.isEmpty()) {
            problems.add("shard-$shardId produced no TEST-*.xml files in ${execution.shard.xmlOutputDir.absolutePath}")
        }

        shardMetrics.add(
            ShardMetricSnapshot(
                shardId = shardId,
                suiteCount = plan.suites.size,
                caseCount = summary.executedCount,
                processStartMs = execution.processStartMs,
                processEndMs = execution.processEndMs,
                runStartMs = summary.runStartMs,
                runEndMs = summary.runEndMs,
                runDurationMs = summary.runDurationMs,
                firstSpecOuterStartMs = summary.firstSpecOuterStartMs,
                lastSpecOuterEndMs = summary.lastSpecOuterEndMs,
            ),
        )
    }

    val expectedSuiteFqns = discoveredSuites.map { it.fqn }.toSet()
    val missingFromUnion = (expectedSuiteFqns - observedOuterMsByFqn.keys).sorted()
    if (missingFromUnion.isNotEmpty()) {
        problems.add(
            "Union of executed shards missed ${missingFromUnion.size} discovered suite(s): ${missingFromUnion.joinToString(", ")}",
        )
    }

    val runOverlapPeak = computePeakIntervalOverlap(
        shardMetrics.map { it.runStartMs to it.runEndMs },
    )
    val processOverlapPeak = computePeakIntervalOverlap(
        shardMetrics.map { it.processStartMs to it.processEndMs },
    )
    val specOverlapPeak = computePeakIntervalOverlap(
        shardMetrics.mapNotNull { metric ->
            val start = metric.firstSpecOuterStartMs
            val end = metric.lastSpecOuterEndMs
            if (start != null && end != null && end > start) start to end else null
        },
    )

    if (requestedShards >= 2 && runOverlapPeak < 2) {
        val windows = shardMetrics.joinToString(", ") { m ->
            "shard-${m.shardId}=[${m.runStartMs}..${m.runEndMs}]"
        }
        problems.add(
            "Expected real Karma process time overlap across $requestedShards shards (runOverlapPeak >= 2), " +
                "but measured runOverlapPeak=$runOverlapPeak, processOverlapPeak=$processOverlapPeak ($windows)",
        )
    }

    if (problems.isNotEmpty()) {
        cleanDirectoryContents(aggregatedXmlDir)
        throw GradleException(
            "$WASM_SHARDED_TEST_TASK_NAME failed ($requestedShards shard(s), runId=$runId, wall=${wallDurationMs}ms):\n" +
                problems.joinToString("\n") { "  - $it" },
        )
    }

    // All shards validated with zero violations and exact disjoint coverage: publish aggregated XML.
    cleanDirectoryContents(aggregatedXmlDir)
    val targetPath = aggregatedXmlDir.toPath()
    for (execution in executions) {
        val xmlFiles = execution.shard.xmlOutputDir
            .listFiles { f -> f.isFile && f.name.startsWith("TEST-") && f.name.endsWith(".xml") }
            ?.sortedBy { it.name }
            .orEmpty()
        for (xmlFile in xmlFiles) {
            val destination = targetPath.resolve(xmlFile.name)
            if (Files.exists(destination)) {
                throw GradleException("Colliding aggregated JUnit XML filename: ${xmlFile.name}")
            }
            Files.copy(xmlFile.toPath(), destination, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    val totalAssignableOuterMs = allSuiteOuterDurations.sumOf { it.second }
    val heaviestSuite = allSuiteOuterDurations.maxByOrNull { it.second }
    val maxSuiteOuterMs = heaviestSuite?.second ?: 0L
    val maxSuiteName = heaviestSuite?.first ?: "none"

    val shardFixedEstimates = executions.mapNotNull { execution ->
        val summary = parsedByShard[execution.shard.plan.shardId] ?: return@mapNotNull null
        val shardSuiteSum = summary.suites.sumOf { it.outerDurationMs }
        max(0L, summary.runDurationMs - shardSuiteSum)
    }
    val estimatedFixedOverheadMs = shardFixedEstimates.minOrNull() ?: 0L
    val theoreticalLowerBoundMs = estimatedFixedOverheadMs + max(
        maxSuiteOuterMs,
        totalAssignableOuterMs / requestedShards.toLong(),
    )

    return AggregatedShardValidation(
        totalExecutedCases = seenLeafCases.size,
        runOverlapPeak = runOverlapPeak,
        specOverlapPeak = specOverlapPeak,
        processOverlapPeak = processOverlapPeak,
        estimatedFixedOverheadMs = estimatedFixedOverheadMs,
        totalAssignableOuterMs = totalAssignableOuterMs,
        maxSuiteOuterMs = maxSuiteOuterMs,
        maxSuiteName = maxSuiteName,
        theoreticalLowerBoundMs = theoreticalLowerBoundMs,
        observedOuterMsByFqn = observedOuterMsByFqn,
        shardMetrics = shardMetrics,
    )
}

internal fun computePeakIntervalOverlap(intervals: List<Pair<Long, Long>>): Int {
    val events = ArrayList<Pair<Long, Int>>(intervals.size * 2)
    for ((start, end) in intervals) {
        if (end > start) {
            events.add(start to 1)
            events.add(end to -1)
        }
    }
    // End events (-1) sort before start events (+1) at identical timestamps so touching intervals do not count as overlap.
    events.sortWith(compareBy<Pair<Long, Int>> { it.first }.thenBy { it.second })
    var active = 0
    var peak = 0
    for ((_, delta) in events) {
        active += delta
        if (active > peak) {
            peak = active
        }
    }
    return peak
}

private fun parseInjectDuplicateExecuteTargets(rawSpec: String, shardCount: Int): Set<Int> {
    val trimmed = rawSpec.trim()
    if (trimmed.isEmpty() || trimmed == "0" || trimmed.equals("false", ignoreCase = true)) {
        return emptySet()
    }
    if (trimmed.equals("all", ignoreCase = true)) {
        return (1..shardCount).toSet()
    }
    if (trimmed.equals("true", ignoreCase = true)) {
        return setOf(1)
    }
    val numeric = trimmed.removePrefix("shard:").removePrefix("shard-").toIntOrNull()
        ?: throw GradleException(
            "Invalid $SHARD_INJECT_DUPLICATE_EXECUTE_ENV='$rawSpec': expected empty, '1'..'$shardCount', 'shard:<id>', or 'all'.",
        )
    if (numeric !in 1..shardCount) {
        throw GradleException(
            "Invalid $SHARD_INJECT_DUPLICATE_EXECUTE_ENV='$rawSpec': target shard $numeric is outside 1..$shardCount.",
        )
    }
    return setOf(numeric)
}

private fun cleanStaleShardWorkDirectories(workRoot: File) {
    val children = workRoot.listFiles() ?: return
    for (child in children) {
        if (child.isDirectory && child.name.startsWith("shard-")) {
            if (!child.deleteRecursively()) {
                throw GradleException("Failed to clean stale Wasm shard directory: ${child.absolutePath}")
            }
        }
    }
}

private fun cleanDirectoryContents(dir: File) {
    if (!dir.exists()) return
    val children = dir.listFiles() ?: return
    for (child in children) {
        if (!child.deleteRecursively()) {
            throw GradleException("Failed to clear stale report entry: ${child.absolutePath}")
        }
    }
}

private fun readLogTail(logFile: File, maxLines: Int = 60): String {
    if (!logFile.isFile) return ""
    val lines = runCatching { logFile.readLines(StandardCharsets.UTF_8) }.getOrNull().orEmpty()
    if (lines.isEmpty()) return ""
    val tail = lines.takeLast(maxLines).joinToString("\n")
    return "\n    Log tail (${logFile.name}):\n" + tail.lines().joinToString("\n") { "      | $it" }
}

private fun loadHistoricalSuiteOuterTimings(historyFile: File): Map<String, Long> {
    if (!historyFile.isFile) return emptyMap()
    return runCatching {
        val parsed = MiniJsonParser(historyFile.readText(StandardCharsets.UTF_8)).parseObject()
        val suitesMap = parsed["suites"] as? Map<*, *> ?: return@runCatching emptyMap()
        val out = LinkedHashMap<String, Long>()
        for ((key, value) in suitesMap) {
            val suiteKey = key as? String ?: continue
            val ms = (value as? Number)?.toLong() ?: continue
            if (ms > 0L) {
                out[suiteKey] = ms
            }
        }
        out
    }.getOrDefault(emptyMap())
}

private fun persistHistoricalSuiteOuterTimings(
    historyFile: File,
    observedSuiteOuterMs: Map<String, Long>,
) {
    if (observedSuiteOuterMs.isEmpty()) return
    Files.createDirectories(historyFile.parentFile.toPath())
    val entriesJson = observedSuiteOuterMs.entries
        .sortedBy { it.key }
        .joinToString(",\n    ") { (fqn, ms) -> "${jsString(fqn)}: $ms" }
    val content = """
        |{
        |  "schemaVersion": 1,
        |  "timingModel": "outer_mocha_wrapper",
        |  "suites": {
        |    $entriesJson
        |  }
        |}
    """.trimMargin() + "\n"
    historyFile.writeText(content, StandardCharsets.UTF_8)
}

private fun writeRunSummaryJson(
    summaryFile: File,
    runId: String,
    requestedShards: Int,
    validation: AggregatedShardValidation,
    wallDurationMs: Long,
) {
    Files.createDirectories(summaryFile.parentFile.toPath())
    val shardsJson = validation.shardMetrics.joinToString(",\n    ") { m ->
        """{"shardId": ${m.shardId}, "suiteCount": ${m.suiteCount}, "caseCount": ${m.caseCount}, """ +
            """"processStartMs": ${m.processStartMs}, "processEndMs": ${m.processEndMs}, """ +
            """"runStartMs": ${m.runStartMs}, "runEndMs": ${m.runEndMs}, "runDurationMs": ${m.runDurationMs}, """ +
            """"firstSpecOuterStartMs": ${m.firstSpecOuterStartMs ?: "null"}, """ +
            """"lastSpecOuterEndMs": ${m.lastSpecOuterEndMs ?: "null"}}"""
    }
    val content = """
        |{
        |  "schemaVersion": 1,
        |  "runId": ${jsString(runId)},
        |  "shardCount": $requestedShards,
        |  "timingModel": "outer_mocha_wrapper",
        |  "totalExecutedCases": ${validation.totalExecutedCases},
        |  "measuredWallMs": $wallDurationMs,
        |  "estimatedFixedOverheadMs": ${validation.estimatedFixedOverheadMs},
        |  "totalAssignableOuterMs": ${validation.totalAssignableOuterMs},
        |  "maxSuiteOuterMs": ${validation.maxSuiteOuterMs},
        |  "maxSuiteName": ${jsString(validation.maxSuiteName)},
        |  "theoreticalLowerBoundMs": ${validation.theoreticalLowerBoundMs},
        |  "runOverlapPeak": ${validation.runOverlapPeak},
        |  "specOverlapPeak": ${validation.specOverlapPeak},
        |  "processOverlapPeak": ${validation.processOverlapPeak},
        |  "shards": [
        |    $shardsJson
        |  ]
        |}
    """.trimMargin() + "\n"
    summaryFile.writeText(content, StandardCharsets.UTF_8)
}

private fun parseShardSummaryJson(rawJson: String): ParsedShardSummary {
    val root = MiniJsonParser(rawJson).parseObject()
    val violations = (root["violations"] as? List<*>).orEmpty().mapNotNull { item ->
        val obj = item as? Map<*, *> ?: return@mapNotNull null
        ParsedShardViolation(
            code = obj["code"] as? String ?: "UNKNOWN",
            message = obj["message"] as? String ?: "",
            attempt = (obj["attempt"] as? Number)?.toInt() ?: 0,
        )
    }
    val browserErrors = (root["browserErrors"] as? List<*>).orEmpty().mapNotNull { item ->
        when (item) {
            is Map<*, *> -> item["message"] as? String
            is String -> item
            else -> null
        }
    }
    val suites = (root["suites"] as? List<*>).orEmpty().mapNotNull { item ->
        val obj = item as? Map<*, *> ?: return@mapNotNull null
        ParsedShardSuite(
            classname = obj["classname"] as? String ?: return@mapNotNull null,
            shortName = obj["shortName"] as? String ?: "",
            caseCount = (obj["caseCount"] as? Number)?.toInt() ?: 0,
            failedCount = (obj["failedCount"] as? Number)?.toInt() ?: 0,
            skippedCount = (obj["skippedCount"] as? Number)?.toInt() ?: 0,
            outerDurationMs = (obj["outerDurationMs"] as? Number)?.toLong() ?: 0L,
            firstOuterStartMs = (obj["firstOuterStartMs"] as? Number)?.toLong() ?: 0L,
            lastOuterEndMs = (obj["lastOuterEndMs"] as? Number)?.toLong() ?: 0L,
            xmlFile = obj["xmlFile"] as? String,
        )
    }
    val cases = (root["cases"] as? List<*>).orEmpty().mapNotNull { item ->
        val obj = item as? Map<*, *> ?: return@mapNotNull null
        ParsedShardCase(
            classname = obj["classname"] as? String ?: return@mapNotNull null,
            name = obj["name"] as? String ?: return@mapNotNull null,
            success = obj["success"] as? Boolean ?: false,
            skipped = obj["skipped"] as? Boolean ?: false,
            attempt = (obj["attempt"] as? Number)?.toInt() ?: 0,
        )
    }
    return ParsedShardSummary(
        runId = root["runId"] as? String ?: "",
        shardId = (root["shardId"] as? Number)?.toInt() ?: -1,
        passed = root["passed"] as? Boolean ?: false,
        gatePassed = root["gatePassed"] as? Boolean ?: false,
        runStartMs = (root["runStartMs"] as? Number)?.toLong() ?: 0L,
        runEndMs = (root["runEndMs"] as? Number)?.toLong() ?: 0L,
        runDurationMs = (root["runDurationMs"] as? Number)?.toLong() ?: 0L,
        firstSpecOuterStartMs = (root["firstSpecOuterStartMs"] as? Number)?.toLong(),
        lastSpecOuterEndMs = (root["lastSpecOuterEndMs"] as? Number)?.toLong(),
        attempts = (root["attempts"] as? Number)?.toInt() ?: 0,
        browserRegisterCount = (root["browserRegisterCount"] as? Number)?.toInt() ?: 0,
        browserStartCount = (root["browserStartCount"] as? Number)?.toInt() ?: 0,
        runCompleteSeen = root["runCompleteSeen"] as? Boolean ?: false,
        disconnected = root["disconnected"] as? Boolean ?: false,
        runError = root["runError"] as? Boolean ?: false,
        executedCount = (root["executedCount"] as? Number)?.toInt() ?: 0,
        failedCount = (root["failedCount"] as? Number)?.toInt() ?: 0,
        skippedCount = (root["skippedCount"] as? Number)?.toInt() ?: 0,
        violations = violations,
        browserErrors = browserErrors,
        suites = suites,
        cases = cases,
    )
}

private fun jsString(value: String): String {
    val sb = StringBuilder(value.length + 2)
    sb.append('"')
    for (ch in value) {
        when (ch) {
            '\\' -> sb.append("\\\\")
            '"' -> sb.append("\\\"")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            '\u2028' -> sb.append("\\u2028")
            '\u2029' -> sb.append("\\u2029")
            else -> if (ch.code < 0x20 || ch == '\u2B25' || ch == '\u2198') {
                sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
            } else {
                sb.append(ch)
            }
        }
    }
    sb.append('"')
    return sb.toString()
}

private class MiniJsonParser(private val text: String) {
    private var index: Int = 0

    fun parseObject(): Map<String, Any?> {
        skipWs()
        val obj = readObject()
        skipWs()
        if (index != text.length) {
            throw IllegalArgumentException("Unexpected trailing JSON content at offset $index")
        }
        return obj
    }

    private fun readValue(): Any? {
        skipWs()
        if (index >= text.length) throw IllegalArgumentException("Unexpected end of JSON input")
        return when (text[index]) {
            '{' -> readObject()
            '[' -> readArray()
            '"' -> readString()
            't' -> {
                expectLiteral("true")
                true
            }
            'f' -> {
                expectLiteral("false")
                false
            }
            'n' -> {
                expectLiteral("null")
                null
            }
            '-', in '0'..'9' -> readNumber()
            else -> throw IllegalArgumentException("Unexpected JSON character '${text[index]}' at offset $index")
        }
    }

    private fun readObject(): Map<String, Any?> {
        expectChar('{')
        skipWs()
        val map = LinkedHashMap<String, Any?>()
        if (peekChar() == '}') {
            index += 1
            return map
        }
        while (true) {
            skipWs()
            val key = readString()
            skipWs()
            expectChar(':')
            val value = readValue()
            map[key] = value
            skipWs()
            when (peekChar()) {
                ',' -> index += 1
                '}' -> {
                    index += 1
                    return map
                }
                else -> throw IllegalArgumentException("Expected ',' or '}' in JSON object at offset $index")
            }
        }
    }

    private fun readArray(): List<Any?> {
        expectChar('[')
        skipWs()
        val list = ArrayList<Any?>()
        if (peekChar() == ']') {
            index += 1
            return list
        }
        while (true) {
            list.add(readValue())
            skipWs()
            when (peekChar()) {
                ',' -> index += 1
                ']' -> {
                    index += 1
                    return list
                }
                else -> throw IllegalArgumentException("Expected ',' or ']' in JSON array at offset $index")
            }
        }
    }

    private fun readString(): String {
        expectChar('"')
        val sb = StringBuilder()
        while (index < text.length) {
            val c = text[index++]
            when (c) {
                '"' -> return sb.toString()
                '\\' -> {
                    if (index >= text.length) throw IllegalArgumentException("Unterminated escape in JSON string")
                    when (val esc = text[index++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (index + 4 > text.length) {
                                throw IllegalArgumentException("Incomplete \\u escape in JSON string")
                            }
                            val hex = text.substring(index, index + 4)
                            sb.append(hex.toInt(16).toChar())
                            index += 4
                        }
                        else -> throw IllegalArgumentException("Invalid JSON escape '\\$esc' at offset $index")
                    }
                }
                else -> sb.append(c)
            }
        }
        throw IllegalArgumentException("Unterminated JSON string")
    }

    private fun readNumber(): Number {
        val start = index
        if (peekChar() == '-') index += 1
        while (index < text.length && text[index] in '0'..'9') index += 1
        var isFloat = false
        if (index < text.length && text[index] == '.') {
            isFloat = true
            index += 1
            while (index < text.length && text[index] in '0'..'9') index += 1
        }
        if (index < text.length && (text[index] == 'e' || text[index] == 'E')) {
            isFloat = true
            index += 1
            if (index < text.length && (text[index] == '+' || text[index] == '-')) index += 1
            while (index < text.length && text[index] in '0'..'9') index += 1
        }
        val token = text.substring(start, index)
        return if (isFloat) token.toDouble() else token.toLong()
    }

    private fun expectLiteral(literal: String) {
        if (!text.startsWith(literal, index)) {
            throw IllegalArgumentException("Expected '$literal' at offset $index")
        }
        index += literal.length
    }

    private fun expectChar(expected: Char) {
        if (index >= text.length || text[index] != expected) {
            throw IllegalArgumentException("Expected '$expected' at offset $index")
        }
        index += 1
    }

    private fun peekChar(): Char? = if (index < text.length) text[index] else null

    private fun skipWs() {
        while (index < text.length && text[index] in charArrayOf(' ', '\t', '\r', '\n')) {
            index += 1
        }
    }
}
