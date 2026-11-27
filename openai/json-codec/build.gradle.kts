plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    sourceSets {
        // This project exposes a concrete Json policy, not a separate port.
        named("specMain") {
            dependencies {
                api(libs.kotlinx.serialization.json)
            }
        }
    }
}
