plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-component-view")
    alias(libs.plugins.compose.multiplatform)
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":app-component-settings-viewmodel"))
            api(project(":app-component-widgets"))
            api(compose.runtime)
        }
        commonMain.dependencies {
            implementation(libs.kotlin.logging)
        }
    }
}
