plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":agent-core-state"))
            api(project(":agent-core-turn"))
            api(project(":agent-core-storage"))
            api(project(":agent-core-context-settings"))
            api(project(":openai-models"))
            api(libs.kotlinx.coroutines.core)
        }
        commonMain.dependencies {
            implementation(project(":openai-json-codec"))
            implementation(libs.kotlinx.serialization.json)
        }
        jvmMain.dependencies {
            api(project(":acp-backend"))
            api(project(":agent-core-runtime-contract"))
            api(project(":openai-client"))
            api(project(":openai-model-catalog"))
            implementation(project(":agent-core-context"))
            implementation(project(":mcp-contract"))
            implementation(project(":tool-apply-patch"))
            implementation(project(":tool-await-event"))
            implementation(project(":tool-read-media"))
            implementation(project(":tool-request-user-input"))
            implementation(project(":tool-spawn-terminal"))
            implementation(project(":utils-coroutines"))
            implementation(libs.kotlin.logging)
        }
        jvmTest.dependencies {
            implementation(project(":agent-core-turn-in-memory"))
            implementation(project(":provider-llm-test"))
            implementation(project(":utils-test-model-dsl"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
