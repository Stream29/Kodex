@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)

import org.jetbrains.kotlin.gradle.plugin.KotlinHierarchyTemplate

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-shared")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
}

val sqliteWorkerAssets = registerAssetConsumer("sqliteWorkerAssets", ":utils-sqlite-worker", "sqliteWorkerAssetsElements")

kotlin {
    applyHierarchyTemplate(KotlinHierarchyTemplate.default) {
        common {
            group("sqlx4k") {
                withJvm()
                withNative()
            }
        }
    }

    sourceSets {
        named("specMain").dependencies {
            api(libs.kotlinx.coroutines.core)
        }
        val sqlx4kMain = named("sqlx4kMain") {
            dependencies {
                implementation(libs.sqlx4k.sqlite)
                implementation(libs.kotlinx.io.core)
            }
        }
        nativeMain {
            dependsOn(sqlx4kMain.get())
        }
        wasmJsMain.dependencies {
            implementation(project(":utils-browser"))
            implementation(libs.kotlinx.browser)
        }
    }
}

val sqliteWasmVersion = libs.versions.sqlite.wasm.get()
val sqliteWasmArchive = tasks.register<DownloadSqliteWasm>("downloadSqliteWasm") {
    version.set(sqliteWasmVersion)
    sha256.set("06aaad2dd0b58a46631000a31a4469afff4abeffbc383f37372b6590396d9bbd")
    archive.set(layout.buildDirectory.file("sqlite/sqlite-wasm-$sqliteWasmVersion.tgz"))
}

val sqliteWasmContents = tarTree(resources.gzip(sqliteWasmArchive.flatMap { it.archive }))
val webAssets = tasks.register<Sync>("sqliteWebAssets") {
    dependsOn(sqliteWasmArchive)
    from(sqliteWorkerAssets)
    from(sqliteWasmContents) {
        include("package/dist/index.mjs", "package/dist/sqlite3.wasm")
        eachFile { path = if (name == "index.mjs") "kodex-sqlite-runtime.js" else name }
        includeEmptyDirs = false
    }
    into(layout.buildDirectory.dir("sqlite/web"))
}

configurations.create("sqliteWebAssetsElements") {
    isCanBeConsumed = true
    isCanBeResolved = false
    outgoing.artifact(layout.buildDirectory.dir("sqlite/web")) { builtBy(webAssets) }
}
