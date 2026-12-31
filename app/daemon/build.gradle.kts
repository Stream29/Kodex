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
        compilations.getByName("main").cinterops.create("regular") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/regular.def"))
            val include = project.layout.settingsDirectory.dir("app/native/include").asFile
            includeDirs(include)
            compilerOpts("-I${include.absolutePath}")
            if (konanTarget.family == Family.LINUX) compilerOpts("-D_GNU_SOURCE")
            if (konanTarget.family == Family.MINGW) compilerOpts("-D_WIN32_WINNT=0x0600")
        }
        if (konanTarget.family == Family.MINGW) {
            compilations.getByName("main").cinterops.create("kodexInstallWindows") {
                definitionFile.set(project.file("src/nativeInterop/cinterop/kodex_install_windows.def"))
                val cinteropDir = project.file("src/nativeInterop/cinterop")
                includeDirs(cinteropDir)
                compilerOpts(
                    "-I${cinteropDir.absolutePath}",
                    "-D_WIN32_WINNT=0x0A00",
                    "-DNTDDI_VERSION=0x0A000006",
                )
            }
            compilations.getByName("main").cinterops.create("kodexDaemonWindowsHandoff") {
                definitionFile.set(project.file("src/nativeInterop/cinterop/kodex_daemon_windows_handoff.def"))
                val cinteropDir = project.file("src/nativeInterop/cinterop")
                includeDirs(cinteropDir)
                compilerOpts(
                    "-I${cinteropDir.absolutePath}",
                    "-D_WIN32_WINNT=0x0A00",
                    "-DNTDDI_VERSION=0x0A000006",
                )
            }
        }
    }
    sourceSets {
        linuxMain { dependsOn(getByName("posixMain")) }
        macosMain { dependsOn(getByName("posixMain")) }
        named("specMain").dependencies {
            api(project(":environment-protocol"))
            api(project(":agent-core-history"))
            api(project(":utils-kotlinx-io-coroutines"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
            api(libs.kotlinx.serialization.json)
            api(libs.ktor.client.core)
        }
        commonMain.dependencies {
            implementation(project(":agent-core-context-settings"))
            implementation(project(":auth-contract"))
            implementation(project(":mcp-backend"))
            implementation(project(":rpc-protocol"))
            implementation(project(":tool-apply-patch"))
            implementation(project(":tool-spawn-terminal"))
            implementation(project(":tool-spawn-terminal-contract"))
            implementation(project(":utils-coroutines"))
            implementation(project(":utils-ktor-client-ext"))
            implementation(project(":utils-os-environment"))
            implementation(project(":utils-process-client"))
            implementation(project(":utils-shell-client"))
            implementation(project(":utils-shell-client-system"))
            implementation(project(":utils-zlib"))
            implementation(libs.kaml)
            implementation(libs.kotlincrypto.sha2)
            implementation(libs.kotlin.logging)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.websockets)
            implementation(libs.ktor.http)
            implementation(libs.ktor.websockets)
        }
        jvmMain.dependencies {
            implementation(libs.ktor.client.cio)
        }
        nativeMain.dependencies {
            implementation(project(":utils-external-url"))
        }
    }
}
