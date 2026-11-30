import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-host")
    id("kodex.kmp-jvm")
    id("kodex.ktor-native-network-override")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.kmp-tests")
}

kotlin {
    targets.withType<KotlinNativeTarget>().configureEach {
        binaries.executable {
            baseName = "kodex-agent"
            entryPoint = "io.github.stream29.kodex.clientagent.main"
        }
    }

    sourceSets {
        named("specMain").dependencies {
            api(project(":env-control-protocol"))
            api(project(":agent-storage-clean-models"))
            api(project(":mcp-contract"))
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
            api(libs.kotlinx.serialization.json)
            api(libs.ktor.client.core)
        }
        commonMain.dependencies {
            implementation(project(":agent-context"))
            implementation(project(":agent-context-settings"))
            implementation(project(":hook-notification"))
            implementation(project(":mcp-backend"))
            implementation(project(":openai-json-codec"))
            implementation(project(":openai-models"))
            implementation(project(":rpc-models"))
            implementation(project(":tool-apply-patch"))
            implementation(project(":tool-core"))
            implementation(project(":tool-read-media"))
            implementation(project(":tool-read-media-contract"))
            implementation(project(":tool-unified-exec"))
            implementation(project(":tool-unified-exec-contract"))
            implementation(project(":utils-coroutines"))
            implementation(project(":utils-kotlinx-io-coroutines"))
            implementation(project(":utils-ktor-client-ext"))
            implementation(project(":utils-os-environment"))
            implementation(project(":utils-process-client"))
            implementation(project(":utils-shell-client"))
            implementation(project(":utils-shell-client-system"))
            implementation(libs.clikt.core)
            implementation(libs.kaml)
            implementation(libs.kotlin.logging)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.websockets)
            implementation(libs.ktor.http)
            implementation(libs.ktor.websockets)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.server.cio)
            implementation(libs.ktor.server.core)
            implementation(libs.ktor.server.websockets)
        }
        jvmTest.dependencies {
            runtimeOnly(libs.slf4j.simple)
        }
    }
}
