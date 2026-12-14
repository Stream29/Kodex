plugins {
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
                api(project(":agent-context-settings"))
                api(project(":agent-storage-core"))
                api(project(":agent-storage-clean-models"))
                api(project(":agent-turn-contract"))
                api(project(":openai-models"))
            }
        }
    }
}
