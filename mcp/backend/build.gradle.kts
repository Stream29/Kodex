plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-host")
    id("kodex.kmp-jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.kmp-tests")
}

val releaseVersion = kodexReleaseVersion
val generateMcpClientVersion = tasks.register<GenerateKodexVersion>("generateMcpClientVersion") {
    applicationVersion.set(releaseVersion)
    packageName.set("io.github.stream29.kodex.mcp.impl")
    outputFile.set(layout.buildDirectory.file("generated/version/McpClientVersion.kt"))
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":mcp-contract"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
        }
        commonMain { kotlin.srcDir(generateMcpClientVersion.map { it.outputFile.get().asFile.parentFile }) }
        commonMain.dependencies {
            implementation(project(":utils-coroutines"))
            implementation(project(":utils-ktor-client-ext"))
            implementation(project(":utils-logging-backend-scope"))
            implementation(project(":utils-os-environment"))
            implementation(project(":utils-process-client"))
            implementation(project(":utils-read-write-mutex"))
            implementation(project(":utils-shell-client-system"))
            implementation(libs.mcp.kotlin.sdk.client)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.sse)
            implementation(libs.ktor.utils)
            implementation(libs.kotlin.logging)
            implementation(libs.kotlinx.schema.json)
            implementation(libs.kotlinx.serialization.json)
        }
        linuxMain.dependencies {
            implementation(libs.bundles.ktor.client.linux.engines)
        }
        macosArm64Main.dependencies {
            implementation(libs.bundles.ktor.client.macos.engines)
        }
        mingwX64Main.dependencies {
            implementation(libs.bundles.ktor.client.mingw.engines)
        }
        commonTest.dependencies {
            implementation(project(":openai-json-codec"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
            implementation(libs.ktor.server.cio)
            implementation(libs.ktor.server.core)
        }
    }
}
