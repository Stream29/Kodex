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
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            implementation(project(":rpc-server"))
            implementation(project(":app-backend-settings"))
            implementation(project(":openai-client"))
            implementation(project(":app-rpc-test-support"))
            implementation(project(":app-component-history-viewmodel"))
            implementation(project(":agent-storage-core"))
            implementation(project(":agent-session-test"))
            implementation(project(":openai-client-test"))
            implementation(project(":utils-coroutines"))
            implementation(project(":utils-kotlinx-io-coroutines"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
