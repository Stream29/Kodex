import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-cli")
    id("kodex.kmp-tests")
    alias(libs.plugins.kotlin.serialization)
}

val releaseVersion = kodexReleaseVersion
val generateLauncherVersion = tasks.register<GenerateKodexVersion>("generateLauncherVersion") {
    applicationVersion.set(releaseVersion)
    packageName.set("io.github.stream29.kodex.launcher")
    outputFile.set(layout.buildDirectory.file("generated/version/LauncherVersion.kt"))
}

kotlin {
    targets.withType<KotlinNativeTarget>().configureEach {
        binaries.executable {
            baseName = "kodex"
            entryPoint = "io.github.stream29.kodex.launcher.main"
        }
        compilations.getByName("main").cinterops.create("launcherCache") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/launcher_cache.def"))
        }
        if (name != "mingwX64") {
            compilations.getByName("test") {
                defaultSourceSet.kotlin.srcDir("src/posixTest/kotlin")
                cinterops.create("launcherTestSpawn") {
                    definitionFile.set(project.file("src/nativeInterop/cinterop/launcher_test_spawn.def"))
                }
            }
            val executable = binaries.getExecutable("debug").linkTaskProvider
            val testName = "${name}Test"
            val crossLinked = testName == "linuxArm64Test" && "unpackLinuxArm64Tests" in rootProject.tasks.names
            tasks.withType<KotlinNativeTest>().matching { it.name == testName }.configureEach {
                val launcher = if (crossLinked) {
                    dependsOn(":unpackLinuxArm64Tests")
                    rootProject.layout.buildDirectory.file("linuxArm64-tests/app-launcher/kodex.kexe").get().asFile
                } else {
                    dependsOn(executable)
                    executable.flatMap { it.outputFile }.get()
                }
                inputs.file(launcher)
                environment("KODEX_TEST_LAUNCHER", launcher.absolutePath)
            }
        }
    }
    sourceSets {
        commonMain {
            kotlin.srcDir(generateLauncherVersion.map { it.outputFile.get().asFile.parentFile })
            dependencies {
                implementation(project(":env-control-protocol"))
                implementation(project(":utils-os-environment"))
                implementation(project(":utils-ktor-client-ext"))
                implementation(libs.kotlincrypto.sha2)
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.io.core)
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.ktor.client.core)
            }
        }
        nativeTest.dependencies {
            implementation(libs.ktor.server.core)
            implementation(libs.ktor.server.cio)
        }
    }
}

publishNativeReleaseExecutables(kotlin)
