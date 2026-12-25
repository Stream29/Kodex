plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":acp-contract"))
            api(project(":frontend-component-schedules-viewmodel"))
            api(project(":rpc-protocol"))
            api(project(":agent-session-models"))
            api(project(":environment-protocol"))
            api(project(":tool-spawn-terminal-contract"))
            api(project(":provider-catalog"))
            api(project(":settings-contract"))
            api(project(":openai-models"))
            api(project(":frontend-component-agent-contract"))
            api(project(":frontend-component-session-contract"))
            api(project(":frontend-component-composer-viewmodel"))
            api(project(":frontend-component-runtime-configuration-viewmodel"))
            api(project(":frontend-component-path-picker-viewmodel"))
            api(project(":frontend-component-session-catalog-viewmodel"))
            api(project(":frontend-component-settings-viewmodel"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
        }
        commonMain.dependencies {
            implementation(libs.kotlincrypto.sha2)
            implementation(
                libs.unicode.segmentation.kotlin.get().copy().apply {
                    isTransitive = false
                },
            )
        }
    }
}
