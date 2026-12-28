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
            api(project(":agent-core-history"))
            api(project(":agent-core-turn"))
            api(project(":rpc-protocol"))
            api(project(":environment-protocol"))
            api(project(":openai-models"))
            api(project(":agent-session-models"))
            api(project(":provider-catalog"))
            api(libs.kotlinx.coroutines.core)
        }
    }
}
