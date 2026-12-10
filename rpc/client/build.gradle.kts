plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain") {
            // The old kRPC service declarations stay on disk for T20's cutover.
            kotlin.exclude("**/AgentRuntimeRpc.kt", "**/GlobalRpc.kt")
            dependencies {
                api(project(":acp-contract"))
                api(project(":app-rpc-protocol"))
                api(project(":env-control-protocol"))
                api(project(":rpc-models"))
                api(project(":agent-schedule-contract"))
                api(project(":agent-state-contract"))
                api(project(":mcp-contract"))
                api(project(":agent-storage-clean-models"))
                api(project(":agent-storage-core"))
                api(project(":agent-turn-contract"))
                api(project(":openai-models"))
                api(project(":tool-request-user-input"))
                api(project(":utils-kotlinx-io-serialization"))
                api(libs.kotlinx.coroutines.core)
                api(libs.kotlinx.serialization.core)
                api(libs.kotlinx.serialization.json)
                api(libs.ktor.client.core)
            }
        }
        commonMain.dependencies {
            api(project(":utils-rpc-exception"))
            implementation(libs.cache4k)
            implementation(libs.kotlinx.io.core)
        }
        nativeTest.dependencies {
            implementation(project(":utils-ktor-client-ext"))
            implementation(project(":utils-os-environment"))
        }
        if (providers.gradleProperty("fhpFixtureSmoke").isPresent) {
            linuxX64Test {
                kotlin.srcDirs("src/fhpSmokeTest/kotlin", "src/fhpLinuxX64Test/kotlin")
            }
        }
        commonTest.dependencies {
            implementation(project(":utils-rpc-exception"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.kotlinx.serialization.json)
        }
    }
}
