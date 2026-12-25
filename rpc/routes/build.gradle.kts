plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    sourceSets.named("specMain").dependencies {
        api(project(":rpc-protocol"))
        api(project(":auth-contract"))
        api(project(":provider-catalog"))
        api(project(":settings-contract"))
        api(project(":agent-session-models"))
        api(project(":environment-protocol"))
        api(project(":agent-schedule-contract"))
        api(project(":tool-spawn-terminal-contract"))
        api(project(":eventing-contract"))
        api(project(":agent-core-state"))
        api(project(":tool-request-user-input"))
        api(project(":utils-kotlinx-io-serialization"))
        api(libs.kotlinx.serialization.json)
        api(libs.kotlinx.coroutines.core)
    }
    sourceSets.commonTest.dependencies {
        implementation(project(":rpc-protocol"))
    }
}
