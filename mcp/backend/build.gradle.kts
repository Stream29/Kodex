plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-host")
    id("kodex.kmp-jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.kmp-tests")
}

configurations.configureEach {
    exclude(group = "io.ktor", module = "ktor-server-websockets")
    exclude(group = "io.ktor", module = "ktor-server-core")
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
            api(project(":utils-shell-client-system"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
            api(libs.ktor.client.core)
        }
        commonMain { kotlin.srcDir(generateMcpClientVersion.map { it.outputFile.get().asFile.parentFile }) }
        commonMain.dependencies {
            implementation(project(":utils-coroutines"))
            implementation(project(":utils-ktor-client-ext"))
            implementation(project(":utils-logging-backend-scope"))
            implementation(project(":utils-os-environment"))
            implementation(project(":utils-process-client"))
            implementation(libs.mcp.kotlin.sdk.client)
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
        }
    }
}
