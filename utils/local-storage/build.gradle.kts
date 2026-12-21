@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-shared")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
}

val sqliteWebAssets = configurations.create("sqliteWebAssets") {
    isCanBeConsumed = false
    isCanBeResolved = true
}
dependencies {
    add(sqliteWebAssets.name, project(path = ":utils-sqlite", configuration = "sqliteWebAssetsElements"))
}

kotlin {
    wasmJs {
        browser {
            testTask {
                useKarma {
                    useChromeHeadless()
                    useConfigDirectory(projectDir.resolve("src/wasmJsTest/karma.config.d"))
                }
            }
        }
    }
    sourceSets {
        commonMain.dependencies {
            implementation(project(":utils-sqlite"))
            implementation(libs.kotlinx.coroutines.core)
        }
        jvmMain.dependencies {
            implementation(project(":utils-os-environment"))
        }
        nativeMain.dependencies {
            implementation(project(":utils-os-environment"))
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            implementation(libs.kotlinx.io.core)
        }
        nativeTest.dependencies {
            implementation(libs.kotlinx.io.core)
        }
    }
}

tasks.named("wasmJsBrowserTest") {
    inputs.files(sqliteWebAssets)
}
