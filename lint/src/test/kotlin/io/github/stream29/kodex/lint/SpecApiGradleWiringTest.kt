package io.github.stream29.kodex.lint

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

class SpecApiGradleWiringTest {
    @TempDir
    lateinit var fixture: Path

    @Test
    fun `module tasks exclude spec and test sources and only strict mode fails on findings`() {
        val kodex = Path.of(System.getProperty("kodex.root"))
        val catalog = kodex.resolve("gradle/libs.versions.toml")
        val lintJar = Path.of(System.getProperty("kodex.lint.jar"))
        for (config in listOf("detekt.yml", "detekt-jvm.yml")) {
            val destination = fixture.resolve("lint/$config")
            destination.parent.createDirectories()
            kodex.resolve("lint/$config").copyTo(destination)
        }
        write("gradle/libs.versions.toml", catalog.readText())
        write("settings.gradle.kts", """
            pluginManagement {
                includeBuild(java.io.File(java.net.URI.create("${kodex.resolve("build-logic").toUri()}")))
                repositories { google(); mavenCentral(); gradlePluginPortal() }
            }
            rootProject.name = "spec-api-fixture"
            include(":jvm")
        """.trimIndent())
        val substitution = """
            repositories {
                mavenCentral()
                flatDir { dirs(file(URI.create("${lintJar.parent.toUri()}"))) }
            }
        """.trimIndent()
        write("build.gradle.kts", """
            import java.net.URI

            plugins {
                id("kodex.spec-api-module")
                alias(libs.plugins.kotlin.multiplatform)
            }
            kotlin {
                jvm()
                sourceSets {
                    val specMain = create("specMain")
                    commonMain.get().dependsOn(specMain)
                }
            }
            $substitution
        """.trimIndent())
        write("jvm/build.gradle.kts", """
            import java.net.URI

            plugins { id("kodex.jvm") }
            $substitution
        """.trimIndent())
        write("gradle.properties", "kotlin.internal.suppressGradlePluginErrors=CommonMainOrTestWithDependsOnDiagnostic\n")
        write("src/specMain/kotlin/Allowed.kt", "package fixture\nfun allowedOnlyInSpec() = Unit\n")
        write("src/commonTest/kotlin/TestOnly.kt", "package fixture\nfun testOnly() = Unit\n")
        write("src/commonMain/kotlin/Good.kt", "package fixture\ninternal fun implementationDetail() = Unit\n")
        write("jvm/src/main/kotlin/PublicJvmApi.kt", "package fixture\nfun legalPublicJvmApi() = Unit\n")
        write("jvm/src/main/kotlin/Local.kt", "package sample.impl\ninternal class Local\n")
        write("jvm/src/main/kotlin/UseLocal.kt", "package sample\nimport sample.impl.Local\ninternal val value = Local()\n")

        val clean = runner(":checkSpecApiModule", ":jvm:checkSpecApiModule").build()
        assertEquals(TaskOutcome.SUCCESS, clean.task(":checkSpecApiModuleAnalysis")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, clean.task(":jvm:checkSpecApiModuleAnalysis")?.outcome)

        write("src/commonMain/kotlin/Leak.kt", "package fixture\nfun leakedFromMain() = Unit\n")
        write("jvm/src/main/kotlin/Leak.kt", "package fixture\nimport another.module.impl.Leaked\n")
        val checked = runner(":checkSpecApiModule", ":jvm:checkSpecApiModule", "--continue").buildAndFail()
        assertEquals(TaskOutcome.FAILED, checked.task(":checkSpecApiModuleAnalysis")?.outcome)
        assertEquals(TaskOutcome.FAILED, checked.task(":jvm:checkSpecApiModuleAnalysis")?.outcome)
        val reported = runner(":reportSpecApiModule", ":jvm:reportSpecApiModule").build()
        assertEquals(TaskOutcome.SUCCESS, reported.task(":normalizeSpecApiModuleReport")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, reported.task(":jvm:normalizeSpecApiModuleReport")?.outcome)

        val kmpReport = fixture.resolve("build/reports/spec-api/module.sarif").readText()
        assertTrue("PublicApiOutsideSpec" in kmpReport && "leakedFromMain" in kmpReport, kmpReport)
        assertFalse("Allowed.kt" in kmpReport || "TestOnly.kt" in kmpReport, kmpReport)
        val jvmReport = fixture.resolve("jvm/build/reports/spec-api/module.sarif").readText()
        assertTrue("CrossModuleImplImport" in jvmReport && "another.module.impl.Leaked" in jvmReport, jvmReport)
        assertFalse("PublicJvmApi.kt" in jvmReport, jvmReport)
    }

    private fun runner(vararg tasks: String): GradleRunner = GradleRunner.create()
        .withProjectDir(fixture.toFile())
        .withArguments(*tasks, "--no-configuration-cache", "--max-workers=2", "--stacktrace")

    private fun write(relative: String, contents: String) {
        val file = fixture.resolve(relative)
        file.parent.createDirectories()
        file.writeText(contents)
    }
}
