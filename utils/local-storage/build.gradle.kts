@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat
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
    targets.withType<KotlinNativeTarget>().configureEach {
        val targetName = name
        val output = layout.buildDirectory.dir("sqlite/$targetName")
        val isMac = System.getProperty("os.name") == "Mac OS X"
        val compileSqlite = tasks.register<Exec>("compileBundledSqlite${targetName.replaceFirstChar(Char::uppercaseChar)}") {
            onlyIf { targetName != "macosArm64" || isMac }
            inputs.dir("src/nativeInterop")
            inputs.property("target", targetName)
            outputs.dir(output)
            commandLine("bash", project.file("src/nativeInterop/build-sqlite.sh"), targetName, output.get().asFile)
        }
        compilations["main"].cinterops.create("bundledSqlite") {
            definitionFile.set(output.map { it.file("bundled.def") })
            tasks.named(interopProcessingTaskName).configure { dependsOn(compileSqlite) }
        }
    }
}

val sqliteWasmVersion = libs.versions.sqlite.wasm.get()
val sqliteWasmArchive = tasks.register("downloadSqliteWasm") {
    val archive = layout.buildDirectory.file("sqlite/sqlite-wasm-$sqliteWasmVersion.tgz")
    val sha256 = "06aaad2dd0b58a46631000a31a4469afff4abeffbc383f37372b6590396d9bbd"
    inputs.property("version", sqliteWasmVersion)
    inputs.property("sha256", sha256)
    outputs.file(archive)
    doLast {
        val url = URI("https://registry.npmjs.org/@sqlite.org/sqlite-wasm/-/sqlite-wasm-$sqliteWasmVersion.tgz").toURL()
        val bytes = url.openConnection().apply {
            connectTimeout = 15_000
            readTimeout = 30_000
        }.getInputStream().use { it.readBytes() }
        check(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)) == sha256) {
            "Unexpected @sqlite.org/sqlite-wasm archive SHA-256"
        }
        archive.get().asFile.apply { parentFile.mkdirs(); writeBytes(bytes) }
    }
}

val webAssets = tasks.register<Sync>("sqliteWebAssets") {
    dependsOn(sqliteWasmArchive)
    from(sqliteWasmArchive.map { tarTree(resources.gzip(it.outputs.files.singleFile)) }) {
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
