@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)

import org.jetbrains.kotlin.gradle.plugin.KotlinHierarchyTemplate

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-host")
    id("kodex.kmp-jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.kmp-tests")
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
    sourceSets {
        named("specMain").dependencies {
            api(project(":env-control-protocol"))
            api(project(":agent-storage-clean-models"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
            api(libs.kotlinx.serialization.json)
            api(libs.ktor.client.core)
        }
        commonMain.dependencies {
            implementation(project(":agent-context-settings"))
            implementation(project(":mcp-backend"))
            implementation(project(":tool-apply-patch"))
            implementation(project(":tool-read-media-contract"))
            implementation(project(":tool-spawn-terminal"))
            implementation(project(":tool-spawn-terminal-contract"))
            implementation(project(":utils-coroutines"))
            implementation(project(":utils-images"))
            implementation(project(":utils-kotlinx-io-coroutines"))
            implementation(project(":utils-ktor-client-ext"))
            implementation(project(":utils-os-environment"))
            implementation(project(":utils-process-client"))
            implementation(project(":utils-shell-client"))
            implementation(project(":utils-shell-client-system"))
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
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
            implementation(libs.ktor.server.cio)
            implementation(libs.ktor.server.core)
            implementation(libs.ktor.server.websockets)
        }
        jvmTest.dependencies {
            runtimeOnly(libs.slf4j.simple)
        }
    }
}
