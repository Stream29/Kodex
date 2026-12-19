plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":agent-session-contract"))
    api(project(":eventbus-contract"))
    api(project(":agent-core-history"))
    api(project(":agent-core-storage"))
    api(project(":agent-core-state"))
    api(project(":agent-core-turn"))
    api(project(":agent-core-runtime-contract"))
    api(project(":acp-contract"))
    api(project(":app-rpc-protocol"))
    api(project(":rpc-models"))
    api(project(":environment-protocol"))
    api(project(":openai-models"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlin.logging)
}
