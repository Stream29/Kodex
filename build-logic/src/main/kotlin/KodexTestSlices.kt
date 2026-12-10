import org.gradle.api.Project
import org.gradle.api.file.FileCollection
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register

/** Run a different selection against the ordinary JVM test compilation, with separate reports. */
fun Project.registerJvmTestSlice(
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
    }
}

/**
 * TestBalloon selects by suite/case path via the Gradle TestFilter, which its Gradle plugin
 * translates into `TESTBALLOON_INCLUDE_PATTERNS` / `TESTBALLOON_EXCLUDE_PATTERNS` in a `doFirst`
 * hook (overwriting any static `environment(...)` entries configured earlier).
 */
fun Test.selectTestBalloonCases(include: List<String> = emptyList(), exclude: List<String> = emptyList()) {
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
