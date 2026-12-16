@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)

import org.jetbrains.kotlin.gradle.plugin.KotlinHierarchyTemplate

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-host")
    id("kodex.kmp-jvm")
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
        named("specMain") {
            dependencies {
                api(project(":tool-spawn-terminal-contract"))
                api(project(":openai-models"))
                api(libs.kotlinx.schema.json)
            }
        }
        commonTest.dependencies {
            implementation(project(":utils-shell-client-system"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
    }
}
