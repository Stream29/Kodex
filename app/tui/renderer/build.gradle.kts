plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-view")
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("mosaicTest").dependencies {
            implementation(libs.mosaic.testing)
        }
        named("specMain").dependencies {
            api(project(":app-component-application-view"))
            api(project(":app-component-schedules-viewmodel"))
            api(project(":app-component-session-catalog-view"))
            api(project(":app-tui-components"))
            api(libs.mosaic.runtime)
        }
        named("mosaicMain").dependencies {
            implementation(project(":app-component-widgets"))
            implementation(project(":app-component-path-picker-view"))
            implementation(project(":app-component-schedules-view"))
            implementation(project(":app-component-settings-view"))
            implementation(project(":app-tui-components"))
            implementation(project(":agent-schedule-contract"))
            implementation(project(":utils-external-url"))
            implementation(project(":utils-terminal-text"))
            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlin.logging)
        }
    }
}
