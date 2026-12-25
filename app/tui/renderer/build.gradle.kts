plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-view")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":frontend-component-application-view"))
            api(project(":frontend-component-schedules-viewmodel"))
            api(project(":frontend-component-session-catalog-view"))
            api(project(":app-tui-components"))
            api(libs.mosaic.runtime)
        }
        named("mosaicMain").dependencies {
            implementation(project(":frontend-component-widgets"))
            implementation(project(":frontend-component-path-picker-view"))
            implementation(project(":frontend-component-schedules-view"))
            implementation(project(":frontend-component-settings-view"))
            implementation(project(":app-tui-components"))
            implementation(project(":agent-schedule-contract"))
            implementation(project(":utils-external-url"))
            implementation(project(":utils-terminal-text"))
            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlin.logging)
        }
    }
}
