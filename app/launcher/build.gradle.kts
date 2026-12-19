@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)

import org.jetbrains.kotlin.gradle.plugin.KotlinHierarchyTemplate
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.konan.target.Family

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
    applyHierarchyTemplate(KotlinHierarchyTemplate.default) {
        common {
            group("native") {
                group("posix") {
                    withLinuxX64()
                    withLinuxArm64()
                    withMacosArm64()
                }
            }
        }
    }
    targets.withType<KotlinNativeTarget>().configureEach {
        binaries.executable {
            baseName = "kodex"
            entryPoint = "io.github.stream29.kodex.launcher.main"
        }
        compilations.getByName("main").cinterops.create("launcherCache") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/launcher_cache.def"))
            val nativeIncludeDir = project.layout.settingsDirectory.dir("app/native/include").asFile
            includeDirs(nativeIncludeDir)
            compilerOpts("-I${nativeIncludeDir.absolutePath}")
            if (konanTarget.family == Family.LINUX) {
                compilerOpts("-D_GNU_SOURCE")
            }
            if (konanTarget.family == Family.MINGW) {
                compilerOpts("-D_WIN32_WINNT=0x0600")
            }
        }
    }
    sourceSets {
        commonMain {
            kotlin.srcDir(generateLauncherVersion.map { it.outputFile.get().asFile.parentFile })
            dependencies {
                implementation(project(":environment-protocol"))
                implementation(project(":utils-os-environment"))
                implementation(project(":utils-ktor-client-ext"))
                implementation(libs.kotlincrypto.sha2)
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.io.core)
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.ktor.client.core)
            }
        }
    }
}

publishNativeReleaseExecutables(kotlin)
