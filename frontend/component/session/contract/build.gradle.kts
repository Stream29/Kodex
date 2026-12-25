plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":agent-core-history"))
            api(project(":frontend-component-agent-contract"))
            api(project(":agent-session-models"))
            api(project(":openai-models"))
            api(libs.kotlinx.coroutines.core)
        }
    }
}
