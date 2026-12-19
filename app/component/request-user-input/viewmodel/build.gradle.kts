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
            api(project(":agent-core-history"))
            api(project(":agent-core-turn"))
            api(project(":rpc-models"))
            api(project(":tool-request-user-input"))
            api(libs.kotlinx.coroutines.core)
        }
    }
}
