plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-host")
    id("kodex.kmp-jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":cli-usage"))
            api(project(":agent-core-identity"))
            api(project(":agent-core-history"))
            api(project(":agent-core-storage"))
            api(project(":agent-core-turn"))
            api(project(":agent-schedule-contract"))
            api(project(":agent-session-models"))
            api(project(":acp-contract"))
            api(project(":environment-protocol"))
            api(project(":mcp-contract"))
            api(project(":mcp-result"))
            api(project(":openai-models"))
            api(project(":provider-catalog"))
            api(project(":settings-contract"))
            api(project(":tool-request-user-input"))
            api(project(":tool-spawn-terminal-contract"))
            api(project(":utils-shell-client"))
            api(project(":rpc-protocol"))
            api(project(":rpc-routes"))
            api(libs.kotlinx.serialization.json)
        }
        commonMain.dependencies {
            implementation(project(":eventing-contract"))
            implementation(libs.clikt.core)
        }
    }
}
