plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-component-view")
    alias(libs.plugins.compose.multiplatform)
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":frontend-component-agent-contract"))
            api(project(":frontend-component-history-viewmodel"))
            api(project(":agent-core-history"))
            api(project(":utils-patch"))
            api(project(":tool-spawn-terminal-contract"))
            api(project(":frontend-component-widgets"))
            api(compose.runtime)
        }
    }
}
