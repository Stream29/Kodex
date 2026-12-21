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
            api(project(":agent-core-turn"))
            api(project(":app-rpc-protocol"))
            api(project(":environment-protocol"))
            api(project(":openai-models"))
            api(project(":rpc-models"))
            api(libs.kotlinx.coroutines.core)
        }
    }
}
