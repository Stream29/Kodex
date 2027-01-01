plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":acp-contract"))
            api(project(":rpc-protocol"))
            api(project(":agent-core-state"))
            api(project(":agent-core-history"))
            api(project(":agent-core-storage"))
            api(project(":agent-core-turn"))
            api(project(":eventing-contract"))
            api(project(":frontend-component-agent-contract"))
            api(project(":frontend-component-application-viewmodel"))
            api(project(":frontend-component-path-picker-viewmodel"))
            api(project(":frontend-component-session-catalog-viewmodel"))
            api(project(":frontend-component-session-contract"))
            api(project(":frontend-component-settings-viewmodel"))
            api(project(":environment-protocol"))
            api(project(":mcp-contract"))
            api(project(":openai-models"))
            api(project(":rpc-client"))
            api(project(":rpc-routes"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
        }
        commonMain.dependencies {
            implementation(project(":frontend-component-composer-viewmodel"))
            implementation(project(":frontend-component-history-index-viewmodel"))
            implementation(project(":frontend-component-history-viewmodel"))
            implementation(project(":frontend-component-request-user-input-viewmodel"))
            implementation(project(":frontend-component-runtime-configuration-viewmodel"))
            implementation(project(":utils-sqlite"))
            implementation(libs.kotlinx.collections.immutable)
            implementation(libs.kotlin.logging)
        }
    }
}
