plugins {
    id("kodex.kmp-tests")
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    sourceSets {
        named("specMain") {
            dependencies {
                api(libs.kotlinx.coroutines.core)
                api(libs.kotlinx.serialization.core)
                api(project(":acp-contract"))
                api(project(":agent-core-context-settings"))
                api(project(":agent-core-storage"))
                api(project(":agent-core-history"))
                api(project(":eventbus-contract"))
                api(project(":agent-core-turn"))
                api(project(":openai-models"))
            }
        }
    }
}
