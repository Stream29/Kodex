import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-cli-executable")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.kmp-tests")
}

val generateCliVersion = tasks.register<GenerateKodexVersion>("generateCliVersion") {
    applicationVersion.set(kodexReleaseVersion)
    packageName.set("io.github.stream29.kodex.cli.app")
    outputFile.set(layout.buildDirectory.file("generated/version/CliVersion.kt"))
}

kotlin {
    targets.withType<KotlinNativeTarget>().configureEach {
        compilations.getByName("main").cinterops.create("loginTerminal") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/login_terminal.def"))
        }
    }
    sourceSets {
        named("specMain").dependencies {
            api(libs.kotlinx.serialization.core)
        }
        commonMain.dependencies {
            implementation(libs.kotlin.logging)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.io.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.ktor.client.core)
            implementation(project(":app-client-agent"))
            implementation(project(":app-cli-contract"))
            implementation(project(":app-rpc"))
            implementation(project(":app-rpc-protocol"))
            implementation(project(":app-tui-host"))
            implementation(project(":app-web-host"))
            implementation(project(":env-control-protocol"))
            implementation(project(":mcp-contract"))
            implementation(project(":rpc-client"))
            implementation(project(":utils-external-url"))
            implementation(project(":utils-kotlinx-io-coroutines"))
            implementation(project(":utils-ktor-client-ext"))
            implementation(project(":utils-os-environment"))
        }
        commonMain {
            kotlin.srcDir(generateCliVersion.map { it.outputFile.get().asFile.parentFile })
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }
    }
}

publishNativeReleaseExecutables(kotlin)
