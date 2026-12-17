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
            api(project(":app-rpc-protocol"))
            api(project(":agent-state-contract"))
            api(project(":agent-storage-clean-models"))
            api(project(":agent-storage-core"))
            api(project(":agent-turn-contract"))
            api(project(":app-component-agent-contract"))
            api(project(":app-component-application-viewmodel"))
            api(project(":app-component-path-picker-viewmodel"))
            api(project(":app-component-session-catalog-viewmodel"))
            api(project(":app-component-session-contract"))
            api(project(":app-component-settings-viewmodel"))
            api(project(":env-control-protocol"))
            api(project(":mcp-contract"))
            api(project(":openai-models"))
            api(project(":rpc-client"))
            api(project(":rpc-models"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
        }
        commonMain.dependencies {
            implementation(project(":app-component-composer-viewmodel"))
            implementation(project(":app-component-history-index-viewmodel"))
            implementation(project(":app-component-history-viewmodel"))
            implementation(project(":app-component-request-user-input-viewmodel"))
            implementation(project(":app-component-runtime-configuration-viewmodel"))
            implementation(libs.kotlin.logging)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
