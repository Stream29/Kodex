@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-web")
    id("kodex.kmp-tests")
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    sourceSets {
        commonMain.dependencies { implementation(libs.kotlinx.coroutines.core) }
        wasmJsMain.dependencies { implementation(libs.kotlinx.serialization.json) }
        commonTest.dependencies { implementation(libs.kotlinx.coroutines.test) }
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
    from(sqliteWasmContents) {
        include("package/dist/index.mjs", "package/dist/sqlite3.wasm")
        eachFile { path = if (name == "index.mjs") "kodex-sqlite-runtime.js" else name }
        includeEmptyDirs = false
    }
    from("src/wasmJsMain/resources")
    into(layout.buildDirectory.dir("sqlite/web"))
}

configurations.create("sqliteWebAssetsElements") {
    isCanBeConsumed = true
    isCanBeResolved = false
    outgoing.artifact(layout.buildDirectory.dir("sqlite/web")) { builtBy(webAssets) }
}

val prepareKarmaDirectory = tasks.register<Sync>("prepareKarmaDirectory") {
    from(layout.settingsDirectory.dir("gradle/wasm-karma.config.d"))
    from("src/wasmJsTest/karma.config.d")
    exclude("testBalloonParameters.js")
    into(layout.buildDirectory.dir("sqlite/karma.config.d"))
}

kotlin {
    wasmJs {
        browser {
            testTask {
                useKarma {
                    useChromeHeadless()
                    useConfigDirectory(prepareKarmaDirectory.get().outputs.files.singleFile)
                }
            }
        }
    }
}
tasks.named("wasmJsBrowserTest") {
    inputs.files(webAssets, prepareKarmaDirectory)
}
