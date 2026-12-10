plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":agent-storage-clean-models"))
            api(project(":app-component-agent-contract"))
            api(project(":rpc-models"))
            api(project(":openai-models"))
            api(libs.kotlinx.coroutines.core)
        }
    }
}
