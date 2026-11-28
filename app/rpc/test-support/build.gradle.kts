plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.krpc-utils-patch")
    id("kodex.kmp-cli")
}

// Test fixtures only. No production module may depend on this module.
kotlin {
    sourceSets.named("specMain").dependencies {
        api(project(":agent-session-contract"))
        api(project(":agent-storage-clean-models"))
        api(project(":app-component-application-viewmodel"))
        api(project(":app-rpc"))
        api(project(":openai-client"))
        api(project(":openai-models"))
        api(project(":rpc-connection"))
        api(project(":rpc-models"))
        api(project(":rpc-server"))
        api(project(":utils-mq"))
        api(project(":utils-os-environment"))
        api(project(":utils-stream"))
        api(libs.kotlinx.coroutines.core)
        api(libs.kotlinx.io.core)
    }
    sourceSets.commonMain.dependencies {
        api(project(":openai-client-test"))
        implementation(project(":agent-eventbus"))
        implementation(project(":agent-runtime-contract"))
        implementation(project(":agent-schedule-contract"))
        implementation(project(":agent-session-test"))
        implementation(project(":agent-storage-core"))
        implementation(project(":hook-notification"))
        implementation(project(":rpc-in-memory"))
        implementation(project(":utils-coroutines"))
        implementation(project(":utils-kotlinx-io-coroutines"))
    }
}
