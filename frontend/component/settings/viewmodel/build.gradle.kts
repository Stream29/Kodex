plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":agent-core-context-settings"))
            api(project(":agent-core-turn"))
            api(project(":acp-contract"))
            api(project(":frontend-component-path-picker-viewmodel"))
            api(project(":frontend-component-runtime-configuration-viewmodel"))
            api(project(":frontend-component-session-contract"))
            api(project(":rpc-protocol"))
            api(project(":mcp-contract"))
            api(project(":openai-account-usage"))
            api(project(":openai-models"))
            api(project(":auth-contract"))
            api(project(":environment-protocol"))
            api(project(":provider-catalog"))
            api(project(":settings-contract"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
            implementation(libs.kotlinx.serialization.core)
            implementation(libs.kotlinx.serialization.json)
        }
        commonMain.dependencies {
            implementation(project(":utils-coroutines"))
            implementation(libs.kotlin.logging)
        }
    }
}
