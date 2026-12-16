plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
}

// Multiplatform stateless fake HTTP/SSE fixtures for UI/CLI tests. Zero backend-only or kRPC dependencies.
kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":acp-contract"))
            api(project(":agent-schedule-contract"))
            api(project(":agent-storage-clean-models"))
            api(project(":agent-storage-core"))
            api(project(":agent-turn-contract"))
            api(project(":app-component-application-viewmodel"))
            api(project(":app-rpc"))
            api(project(":env-control-protocol"))
            api(project(":mcp-contract"))
            api(project(":openai-models"))
            api(project(":rpc-client"))
            api(project(":rpc-models"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
        }
        commonMain.dependencies {
            implementation(project(":agent-context-settings"))
            implementation(project(":agent-state-contract"))
            implementation(project(":agent-storage-in-memory"))
            implementation(project(":app-rpc-protocol"))
            implementation(project(":rpc-in-memory"))
            implementation(project(":scheduler-contract"))
            implementation(project(":tool-request-user-input"))
            implementation(project(":utils-rpc-exception"))
            implementation(project(":utils-shell-client"))
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
        }
        val hostMain = create("hostMain") {
            dependsOn(commonMain.get())
        }
        named("nativeMain") { dependsOn(hostMain) }
        jvmMain.get().dependsOn(hostMain)
    }
}
