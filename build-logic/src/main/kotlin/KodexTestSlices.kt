import org.gradle.api.Action
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.internal.tasks.testing.filter.DefaultTestFilter
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.testing.AbstractTestTask
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register

private const val CLEAN_JUNIT_XML_ACTION_KEY: String = "kodex.cleanJunitXmlOnExecute"
private const val TEST_BALLOON_SLICE_KEY: String = "kodex.testBalloonSlice"

/**
 * Validated TestBalloon 1.0.1 element-selection syntax helpers.
 *
 * Bytecode-verified rules from `ListsBasedElementSelection.Companion.patternToRegex`:
 * - Multiple patterns in `TESTBALLOON_INCLUDE_PATTERNS` / `TESTBALLOON_EXCLUDE_PATTERNS` are joined
 *   with `U+2B25` (`PATTERN_SEPARATOR`), never commas or regex alternation.
 * - Each single pattern either declares a custom hierarchy separator as its leading non-letter,
 *   non-`*` character, or defaults to `|` (`DEFAULT_ELEMENT_SEPARATOR`), which TestBalloon maps
 *   internally to `U+2198` (`INTERNAL_ELEMENT_SEPARATOR`).
 * - Unprefixed `U+2198` is forbidden as public selector syntax.
 */
public object TestBalloonSelectors {
    public const val PATTERN_SEPARATOR: Char = '\u2B25'
    public const val DEFAULT_ELEMENT_SEPARATOR: Char = '|'
    public const val INTERNAL_ELEMENT_SEPARATOR: Char = '\u2198'

    public fun definesCustomSeparator(firstChar: Char): Boolean =
        !firstChar.isLetter() && firstChar != '*'

    public fun validateSinglePattern(pattern: String, source: String = "TestBalloon selector") {
        require(pattern.isNotEmpty()) {
            "$source must not contain an empty TestBalloon pattern"
        }
        require(PATTERN_SEPARATOR !in pattern) {
            "$source contains U+2B25 inside a single pattern: '$pattern'. " +
                "Pass separate patterns instead of embedding the multi-pattern joiner."
        }
        require(INTERNAL_ELEMENT_SEPARATOR !in pattern || pattern.startsWith(INTERNAL_ELEMENT_SEPARATOR)) {
            "$source uses unprefixed U+2198 ('$pattern'), which is not valid public TestBalloon " +
                "selector syntax. Use '|' as the default hierarchy separator or declare a leading " +
                "non-letter, non-'*' custom separator."
        }
        require(!definesCustomSeparator(pattern.first()) || pattern.length > 1) {
            "$source declares custom separator prefix '${pattern.first()}' with an empty pattern body"
        }
    }

    public fun validatePatternList(rawPatterns: String, source: String = "TestBalloon pattern list") {
        if (rawPatterns.isEmpty()) return
        val segments = rawPatterns.split(PATTERN_SEPARATOR)
        for (segment in segments) {
            require(segment.isNotEmpty()) {
                "$source contains an empty segment around U+2B25 separator: '$rawPatterns'"
            }
            validateSinglePattern(segment, source)
        }
    }

    public fun joinPatterns(patterns: Iterable<String>): String {
        val validated = patterns.map { pattern ->
            validateSinglePattern(pattern)
            pattern
        }
        return validated.joinToString(PATTERN_SEPARATOR.toString())
    }
}

private class CleanJunitXmlReportDirectoryAction(
    private val reportDirectory: Provider<Directory>,
) : Action<Task> {
    override fun execute(task: Task) {
        val dir = reportDirectory.get().asFile
        if (!dir.exists()) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (!child.deleteRecursively()) {
                throw GradleException("Failed to clear stale JUnit XML entry: ${child.absolutePath}")
            }
        }
    }
}

/**
 * Clears this test task's dedicated `reports.junitXml.outputLocation` in `doFirst`, so stale
 * `TEST-*.xml` reports from earlier executions cannot survive when this task executes, while
 * `UP-TO-DATE` and `FROM-CACHE` outcomes leave cached reports untouched.
 */
internal fun AbstractTestTask.cleanJunitXmlReportOnExecute() {
    if (extensions.extraProperties.has(CLEAN_JUNIT_XML_ACTION_KEY)) return
    extensions.extraProperties.set(CLEAN_JUNIT_XML_ACTION_KEY, true)
    doFirst(
        "kodexCleanJunitXmlReportDirectory",
        CleanJunitXmlReportDirectoryAction(reports.junitXml.outputLocation),
    )
}

/** Run a different selection against the ordinary JVM test compilation, with separate reports. */
public fun Project.registerJvmTestSlice(
    name: String,
    purpose: String,
    extraClasspath: FileCollection = files(),
): TaskProvider<Test> {
    val sources = extensions.getByType<JavaPluginExtension>().sourceSets.named("test")
    val defaultTest = tasks.named<Test>("test")
    return tasks.register<Test>(name) {
        group = "verification"
        description = purpose
        testClassesDirs = sources.get().output.classesDirs
        classpath = sources.get().runtimeClasspath + extraClasspath
        javaLauncher.set(defaultTest.flatMap { it.javaLauncher })
        useJUnitPlatform()
        cleanJunitXmlReportOnExecute()
    }
}

// Register on the root before subprojects apply TestBalloon. Its graph listener snapshots
// includePatterns + commandLineIncludePatterns as a union before installing its doFirst.
internal fun Project.configureTestBalloonSliceSelection() {
    gradle.taskGraph.whenReady {
        for (task in allTasks.filterIsInstance<Test>()) {
            if (!task.extensions.extraProperties.has(TEST_BALLOON_SLICE_KEY)) continue
            val filter = task.filter as DefaultTestFilter
            val requested = filter.commandLineIncludePatterns
            if (requested.isEmpty()) continue
            requested.forEach { TestBalloonSelectors.validateSinglePattern(it, "${task.path} --tests") }
            require(System.getenv("TESTBALLOON_INCLUDE_PATTERNS").isNullOrEmpty()) {
                "${task.path}: TESTBALLOON_INCLUDE_PATTERNS overrides --tests; use only one selector."
            }
            filter.setIncludePatterns()
            filter.isFailOnNoMatchingTests = true
        }
    }
}

/** Preset includes are defaults; exclusions also apply to explicit --tests selections. */
public fun Test.selectTestBalloonCases(
    include: List<String> = emptyList(),
    exclude: List<String> = emptyList(),
) {
    extensions.extraProperties.set(TEST_BALLOON_SLICE_KEY, true)
    for (pattern in include) {
        TestBalloonSelectors.validateSinglePattern(pattern, source = "$path include selector")
    }
    for (pattern in exclude) {
        TestBalloonSelectors.validateSinglePattern(pattern, source = "$path exclude selector")
    }
    filter {
        isFailOnNoMatchingTests = false
        for (pattern in include) {
            includeTestsMatching(pattern)
        }
        for (pattern in exclude) {
            excludeTestsMatching(pattern)
        }
    }
}
