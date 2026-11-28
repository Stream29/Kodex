@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)

import org.jetbrains.kotlin.gradle.plugin.KotlinHierarchyTemplate
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.konan.target.Family

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-host")
    id("kodex.kmp-jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.kmp-tests")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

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

    sourceSets {
        named("specMain").dependencies {
            api(project(":utils-shell-client"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
        }
        commonMain.dependencies {
            api(libs.kotlinx.serialization.core)
            implementation(project(":utils-coroutines"))
            implementation(project(":utils-os-environment"))
            implementation(project(":utils-process-client"))
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.kotlinx.serialization.json)
            implementation(project(":utils-kotlinx-io-coroutines"))
        }
    }

    targets.withType<KotlinNativeTarget>().configureEach {
        if (konanTarget.family == Family.LINUX || konanTarget.family == Family.OSX) {
            if (konanTarget.family == Family.LINUX) {
                binaries.all {
                    linkerOpts("-lutil")
                }
            }
            compilations.named("main") {
                cinterops.create("shellClientSpawn") {
                    defFile(project.file("src/nativeInterop/cinterop/shell_client_spawn.def"))
                    compilerOpts("-I${rootProject.file("utils/posix-fd").absolutePath}")
                    if (konanTarget.family == Family.LINUX) compilerOpts("-D_GNU_SOURCE")
                }
            }
        }
        if (konanTarget.family == Family.MINGW) {
            compilations.named("main") {
                cinterops.create("shellClientConPty") {
                    defFile(project.file("src/nativeInterop/cinterop/shell_client_conpty.def"))
                    compilerOpts("-I${rootProject.file("utils/process-client/src/nativeInterop/cinterop").absolutePath}")
                }
            }
        }
    }
}
