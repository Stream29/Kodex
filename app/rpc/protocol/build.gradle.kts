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
        api(libs.kotlinx.serialization.json)
        api(project(":agent-schedule-contract"))
        api(project(":agent-core-history"))
        api(project(":environment-protocol"))
        api(project(":openai-models"))
        api(project(":openai-account-usage"))
    }
    sourceSets.jvmMain.dependencies {
        implementation(libs.ktor.http)
    }
    sourceSets.jvmTest.dependencies {
        implementation(libs.kaml)
    }
}
