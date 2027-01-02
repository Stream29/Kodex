@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.gradle.api.tasks.Sync
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.Copy

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-web-executable")
    alias(libs.plugins.compose.multiplatform)
}

val browserBootAssets = registerAssetConsumer("browserBootAssets", ":app-browser-boot", "browserBootAssetsElements")

kotlin {
    wasmJs {
        browser {
            commonWebpackConfig { outputFileName = "kodex-admin-web.js" }
        }
    }
    sourceSets {
        commonMain.dependencies {
            implementation(project(":admin-contract"))
            implementation(project(":auth-contract"))
            implementation(project(":app-web-theme"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
        }
        wasmJsMain.dependencies {
            implementation(project(":utils-browser"))
        }
    }
}

val releaseVersion = kodexReleaseVersion
val generateAdminWebVersion = tasks.register<GenerateKodexVersion>("generateAdminWebVersion") {
    applicationVersion.set(releaseVersion)
    packageName.set("io.github.stream29.kodex.app.adminweb")
    outputFile.set(layout.buildDirectory.file("generated/version/AdminWebVersion.kt"))
}
kotlin.sourceSets.named("wasmJsMain") {
    kotlin.srcDir(generateAdminWebVersion.map { it.outputFile.get().asFile.parentFile })
}

tasks.named<Copy>("wasmJsProcessResources") {
    duplicatesStrategy = DuplicatesStrategy.FAIL
    dependsOn(browserBootAssets)
    from(browserBootAssets.flatMap { it.elements }) {
        rename { "admin-boot.js" }
    }
}

val adminBrowserDistribution = tasks.named<Sync>("wasmJsBrowserDistribution")

configurations.create("adminWebDistributionElements") {
    isCanBeConsumed = true
    isCanBeResolved = false
    outgoing.artifact(adminBrowserDistribution.map { it.destinationDir }) {
        builtBy(adminBrowserDistribution)
    }
}
