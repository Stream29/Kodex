import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-cli-executable")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.kmp-tests")
}

kotlin {
    targets.withType<KotlinNativeTarget>().configureEach {
        compilations.getByName("main").cinterops.create("loginTerminal") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/login_terminal.def"))
        }
    }
    sourceSets {
        named("specMain").dependencies {
            api(libs.clikt.core)
            api(project(":acp-contract"))
            api(project(":app-rpc-protocol"))
            api(project(":env-workspace"))
            api(project(":mcp-contract"))
            api(project(":openai-models"))
            api(project(":tool-await-event"))
            api(project(":tool-request-user-input"))
            api(libs.kotlinx.serialization.core)
            api(libs.kotlinx.serialization.json)
        }
        commonMain.dependencies {
            implementation(libs.kaml)
            implementation(libs.kotlin.logging)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlinx.io.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.websockets)
            implementation(project(":agent-schedule-contract"))
            implementation(project(":agent-storage-clean-models"))
            implementation(project(":app-client-agent"))
            implementation(project(":app-rpc"))
            implementation(project(":app-tui-host"))
            implementation(project(":app-web-host"))
            implementation(project(":rpc-client"))
            implementation(project(":rpc-connection"))
            implementation(project(":rpc-models"))
            implementation(project(":tool-unified-exec-contract"))
            implementation(project(":utils-external-url"))
            implementation(project(":utils-kotlinx-io-coroutines"))
            implementation(project(":utils-ktor-client-ext"))
            implementation(project(":utils-os-environment"))
            implementation(project(":utils-shell-client"))
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
            implementation(project(":app-rpc-fake-test-support"))
            implementation(project(":rpc-in-memory"))
        }
    }
}

publishNativeReleaseExecutables(kotlin)
