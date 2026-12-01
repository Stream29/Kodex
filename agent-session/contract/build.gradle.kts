plugins {
    id("kodex.jvm")
}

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
    implementation(project(":utils-coroutines"))
}
