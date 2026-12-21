plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-component-view")
    alias(libs.plugins.compose.multiplatform)
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":app-component-history-index-viewmodel"))
            api(project(":app-component-history-view"))
            api(compose.runtime)
        }
        commonMain.dependencies {
            implementation(project(":app-component-widgets"))
        }
    }
}
