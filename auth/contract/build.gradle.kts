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
        api(project(":auth-login"))
        api(project(":environment-protocol"))
        api(libs.kotlinx.serialization.json)
    }
    sourceSets.commonTest.dependencies {
        implementation(project(":rpc-protocol"))
    }
}
