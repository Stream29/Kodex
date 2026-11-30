plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-jvm-only")
}

kotlin {
    sourceSets {
        named("specMain") {
            dependencies {
                api(project(":agent-context-settings"))
                api(project(":agent-runtime-contract"))
                api(project(":agent-storage-core"))
                api(project(":agent-turn-contract"))
                api(project(":openai-client"))
                api(project(":openai-model-catalog"))
                api(project(":tool-core"))
                api(project(":utils-shell-client"))
                api(libs.kotlinx.coroutines.core)
            }
        }
        commonMain.dependencies {
            implementation(project(":utils-coroutines"))
        }
    }
}
