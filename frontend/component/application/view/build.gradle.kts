plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-component-view")
    alias(libs.plugins.compose.multiplatform)
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":frontend-component-application-viewmodel"))
            api(project(":frontend-component-agent-view"))
            api(project(":frontend-component-composer-view"))
            api(project(":frontend-component-history-index-view"))
            api(project(":frontend-component-session-catalog-view"))
            api(project(":frontend-component-widgets"))
            api(project(":environment-protocol"))
            api(libs.kotlinx.datetime)
            api(compose.runtime)
        }
        commonMain.dependencies {
            implementation(project(":frontend-component-settings-view"))
        }
    }
}
