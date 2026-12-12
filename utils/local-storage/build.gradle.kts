@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.gradle.api.tasks.PathSensitivity
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-shared")
    id("kodex.kmp-tests")
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvm { testRuns["test"].executionTask.configure { useJUnitPlatform() } }
    sourceSets {
        named("specMain").dependencies { api(libs.kotlinx.coroutines.core) }
        nativeMain.dependencies {
            implementation(libs.sqliter.driver)
            implementation(libs.atomicfu)
            implementation(libs.kotlinx.io.core)
            implementation(project(":utils-os-environment"))
        }
        jvmMain.dependencies { implementation(libs.sqlite.jdbc) }
        wasmJsMain.dependencies { implementation(libs.kotlinx.serialization.json) }
        commonTest.dependencies { implementation(libs.kotlinx.coroutines.test) }
        nativeTest.dependencies { implementation(libs.kotlinx.io.core) }
    }
    val hostOs = providers.systemProperty("os.name").get()
    val hostArch = providers.systemProperty("os.arch").get()
    val sqliteSources = layout.projectDirectory.dir("src/nativeInterop")
    targets.withType<KotlinNativeTarget>().configureEach {
        val targetName = name
        val output = layout.buildDirectory.dir("sqlite/$targetName")
        val isMac = hostOs == "Mac OS X"
        val macosSdk = if (targetName == "macosArm64" && isMac) {
            providers.exec { commandLine("xcrun", "--sdk", "macosx", "--show-sdk-build-version") }
                .standardOutput.asText.map(String::trim)
        } else null
        val compileSqlite = tasks.register<Exec>("compileBundledSqlite${targetName.replaceFirstChar(Char::uppercaseChar)}") {
            onlyIf { targetName != "macosArm64" || isMac }
            inputs.file(sqliteSources.file("build-sqlite.sh")).withPathSensitivity(PathSensitivity.RELATIVE)
            inputs.files(sqliteSources.asFileTree.matching { include("sqlite-amalgamation-*.zip") })
                .withPathSensitivity(PathSensitivity.RELATIVE)
            inputs.property("target", targetName)
            inputs.property("compilerHost", "$hostOs/$hostArch")
            if (macosSdk != null) inputs.property("macosSdk", macosSdk)
            outputs.dir(output)
            outputs.cacheIf { true }
            commandLine("bash", sqliteSources.file("build-sqlite.sh").asFile, targetName, output.get().asFile)
        }
        compilations["main"].cinterops.create("bundledSqlite") {
            definitionFile.set(sqliteSources.file("bundled.def"))
            includeDirs.allHeaders(output.map { it.dir("include") })
            extraOpts("-libraryPath", output.get().asFile.absolutePath)
            tasks.named(interopProcessingTaskName).configure {
                dependsOn(compileSqlite)
                inputs.dir(output).withPathSensitivity(PathSensitivity.RELATIVE)
            }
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
