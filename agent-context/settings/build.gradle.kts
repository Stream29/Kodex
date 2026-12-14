plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    sourceSets {
        named("specMain") {
            dependencies {
                api(libs.kotlinx.serialization.core)
                api(project(":agent-storage-clean-models"))
                api(project(":openai-models"))
                api(project(":utils-shell-client"))
                api(project(":env-workspace"))
                api(libs.kotlinx.io.core)
            }
        }
    }
}
