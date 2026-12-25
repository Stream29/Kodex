plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    sourceSets.named("specMain").dependencies {
        api(project(":agent-core-identity"))
        api(project(":agent-core-history"))
        api(project(":agent-core-storage"))
        api(project(":agent-core-turn"))
        api(project(":acp-contract"))
        api(project(":openai-models"))
        api(libs.kotlinx.serialization.json)
    }
    sourceSets.commonTest.dependencies {
        implementation(project(":rpc-protocol"))
        implementation(project(":environment-protocol"))
        implementation(project(":agent-schedule-contract"))
    }
}
