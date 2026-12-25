plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-component-view")
    alias(libs.plugins.compose.multiplatform)
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":agent-core-identity"))
            api(project(":agent-session-models"))
            api(project(":settings-contract"))
            api(libs.kotlinx.datetime)
            api(compose.runtime)
        }
    }
}
