plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-view")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":frontend-component-application-viewmodel"))
            api(project(":rpc-protocol"))
            api(project(":utils-external-url"))
            api(libs.mosaic.runtime)
            api(libs.kotlinx.coroutines.core)
        }
        mosaicMain.dependencies {
            implementation(project(":frontend-component-application-view"))
            implementation(project(":frontend-component-agent-contract"))
            implementation(project(":frontend-component-agent-view"))
            implementation(project(":frontend-component-composer-viewmodel"))
            implementation(project(":frontend-component-history-viewmodel"))
            implementation(project(":frontend-component-history-index-view"))
            implementation(project(":frontend-component-path-picker-viewmodel"))
            implementation(project(":frontend-component-runtime-configuration-viewmodel"))
            implementation(project(":frontend-component-session-contract"))
            implementation(project(":frontend-component-session-catalog-viewmodel"))
            implementation(project(":frontend-component-session-catalog-view"))
            implementation(project(":frontend-component-settings-viewmodel"))
            implementation(project(":frontend-component-settings-view"))
            implementation(project(":app-tui-components"))
            implementation(project(":app-tui-renderer"))
            implementation(project(":openai-models"))
            implementation(project(":utils-coroutines"))
            implementation(project(":utils-terminal-text"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlinx.io.core)
            implementation(libs.mosaic.animation)
            implementation(libs.mosaic.runtime)
        }
    }
}
