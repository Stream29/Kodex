plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.krpc-utils-patch")
    id("kodex.kmp-cli-executable")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(libs.clikt.core)
            api(project(":app-rpc-protocol"))
            api(project(":mcp-contract"))
            api(project(":openai-models"))
            api(project(":tool-request-user-input"))
            api(libs.kotlinx.serialization.core)
            api(libs.kotlinx.serialization.json)
        }
        commonMain.dependencies {
            implementation(libs.kotlin.logging)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlinx.io.core)
            implementation(libs.kotlinx.rpc.krpc.client)
            implementation(libs.kotlinx.rpc.krpc.serialization.json)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.ktor.client.cio)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.websockets)
            implementation(project(":agent-schedule-contract"))
            implementation(project(":agent-storage-clean-models"))
            implementation(project(":agent-storage-core"))
            implementation(project(":app-rpc"))
            implementation(project(":app-tui-host"))
            implementation(project(":rpc-client"))
            implementation(project(":rpc-connection"))
            implementation(project(":rpc-models"))
            implementation(project(":rpc-websocket"))
            implementation(project(":tool-unified-exec"))
            implementation(project(":utils-kodex-home"))
            implementation(project(":utils-kotlinx-io-coroutines"))
            implementation(project(":utils-logging-backend-file"))
            implementation(project(":utils-os-environment"))
            implementation(project(":utils-shell-client"))
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
            implementation(project(":app-backend-settings"))
            implementation(project(":app-rpc-test-support"))
            implementation(project(":openai-client-test"))
            implementation(project(":rpc-in-memory"))
            implementation(project(":rpc-server"))
        }
    }
}
