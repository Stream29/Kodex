plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-cli")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets.named("specMain").dependencies {
        implementation(libs.clikt.core)
        implementation(project(":app-rpc-protocol"))
    }
    sourceSets.jvmTest.dependencies {
        implementation(project(":mcp-contract"))
    }
}
