plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-component-view")
    alias(libs.plugins.compose.multiplatform)
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":frontend-component-schedules-viewmodel"))
            api(compose.runtime)
        }
        commonMain.dependencies {
            implementation(project(":frontend-component-widgets"))
            implementation(libs.kotlinx.datetime)
        }
    }
}
