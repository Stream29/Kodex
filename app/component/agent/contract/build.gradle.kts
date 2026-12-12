plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":acp-contract"))
            api(project(":app-component-composer-viewmodel"))
            api(project(":app-component-runtime-configuration-viewmodel"))
            api(project(":app-component-history-index-viewmodel"))
            api(project(":app-component-request-user-input-viewmodel"))
            api(project(":agent-storage-clean-models"))
            api(project(":agent-storage-core"))
            api(project(":agent-turn-contract"))
            api(project(":app-component-history-viewmodel"))
            api(project(":app-rpc-protocol"))
            api(project(":env-control-protocol"))
            api(project(":openai-models"))
            api(project(":rpc-models"))
            api(project(":tool-spawn-terminal-contract"))
            api(project(":utils-rpc-exception"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
        }
        commonTest.dependencies { implementation(libs.kotlinx.coroutines.test) }
    }
}
