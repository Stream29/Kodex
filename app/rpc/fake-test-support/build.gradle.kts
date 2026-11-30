plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.krpc-utils-patch")
    id("kodex.kmp-cli")
}

// Multiplatform fake RPC fixtures for Native-only UI/CLI tests. Zero backend-only dependencies.
kotlin {
    sourceSets.named("specMain").dependencies {
        api(project(":agent-schedule-contract"))
        api(project(":agent-storage-clean-models"))
        api(project(":agent-storage-core"))
        api(project(":app-component-application-viewmodel"))
        api(project(":app-rpc"))
        api(project(":env-control-protocol"))
        api(project(":mcp-contract"))
        api(project(":openai-models"))
        api(project(":rpc-client"))
        api(project(":rpc-connection"))
        api(project(":rpc-models"))
        api(libs.kotlinx.coroutines.core)
        api(libs.kotlinx.io.core)
        api(libs.kotlinx.rpc.core)
    }
    sourceSets.commonMain.dependencies {
        implementation(project(":agent-context-settings"))
        implementation(project(":agent-storage-in-memory"))
        implementation(project(":app-rpc-protocol"))
        implementation(project(":rpc-in-memory"))
        implementation(project(":tool-request-user-input"))
        implementation(project(":utils-coroutines"))
        implementation(project(":utils-kotlinx-io-coroutines"))
        implementation(project(":utils-rpc-exception"))
        implementation(project(":utils-shell-client"))
        implementation(libs.kotlinx.serialization.json)
    }
}
