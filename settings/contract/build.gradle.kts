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
        api(project(":provider-catalog"))
        api(project(":environment-protocol"))
        api(project(":mcp-contract"))
        api(libs.kotlinx.serialization.json)
    }
    sourceSets.commonTest.dependencies {
        implementation(project(":rpc-protocol"))
    }
    sourceSets.jvmTest.dependencies {
        implementation(libs.kaml)
    }
}
