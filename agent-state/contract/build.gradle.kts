plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
}

kotlin {
    sourceSets {
        named("specMain") {
            dependencies {
                api(libs.kotlinx.coroutines.core)
                api(project(":agent-storage-core"))
                api(project(":agent-storage-clean-models"))
                api(project(":agent-turn-contract"))
                api(project(":openai-models"))
            }
        }
    }
}
