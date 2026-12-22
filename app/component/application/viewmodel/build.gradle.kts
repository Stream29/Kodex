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
            api(project(":app-component-schedules-viewmodel"))
            api(project(":app-rpc-protocol"))
            api(project(":rpc-models"))
            api(project(":openai-models"))
            api(project(":app-component-agent-contract"))
            api(project(":app-component-session-contract"))
            api(project(":app-component-composer-viewmodel"))
            api(project(":app-component-runtime-configuration-viewmodel"))
            api(project(":app-component-path-picker-viewmodel"))
            api(project(":app-component-session-catalog-viewmodel"))
            api(project(":app-component-settings-viewmodel"))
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
