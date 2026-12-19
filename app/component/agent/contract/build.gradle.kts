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
            api(project(":app-component-composer-viewmodel"))
            api(project(":app-component-runtime-configuration-viewmodel"))
            api(project(":app-component-history-index-viewmodel"))
            api(project(":app-component-request-user-input-viewmodel"))
            api(project(":agent-core-history"))
            api(project(":agent-core-storage"))
            api(project(":agent-core-turn"))
            api(project(":app-component-history-viewmodel"))
            api(project(":app-rpc-protocol"))
            api(project(":environment-protocol"))
            api(project(":openai-models"))
            api(project(":rpc-models"))
            api(project(":tool-spawn-terminal-contract"))
            api(project(":utils-rpc-exception"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
        }
    }
}
