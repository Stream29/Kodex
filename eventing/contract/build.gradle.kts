plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets.named("specMain").dependencies {
        api(project(":agent-core-identity"))
        api(project(":agent-core-history"))
        api(project(":agent-core-turn"))
        api(project(":scheduler-contract"))
        api(project(":tool-spawn-terminal-contract"))
        api(libs.kotlinx.coroutines.core)
        api(libs.kotlinx.serialization.json)
    }
    sourceSets.commonTest.dependencies {
        implementation(libs.kotlinx.coroutines.test)
    }
}
