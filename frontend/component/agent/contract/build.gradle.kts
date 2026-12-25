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
            api(project(":frontend-component-composer-viewmodel"))
            api(project(":frontend-component-runtime-configuration-viewmodel"))
            api(project(":frontend-component-history-index-viewmodel"))
            api(project(":frontend-component-request-user-input-viewmodel"))
            api(project(":agent-core-history"))
            api(project(":agent-core-storage"))
            api(project(":agent-core-turn"))
            api(project(":frontend-component-history-viewmodel"))
            api(project(":rpc-protocol"))
            api(project(":environment-protocol"))
            api(project(":openai-models"))
            api(project(":agent-session-models"))
            api(project(":tool-spawn-terminal-contract"))
            api(project(":utils-rpc-exception"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
        }
    }
}
