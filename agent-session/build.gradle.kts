plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":agent-session-contract"))
    api(project(":eventing-contract"))
    api(project(":agent-core-history"))
    api(project(":agent-core-storage"))
    api(project(":agent-core-state"))
    api(project(":agent-core-turn"))
    api(project(":agent-core-runtime-contract"))
    api(project(":acp-contract"))
    implementation(project(":utils-coroutines"))
    implementation(project(":utils-diagnostics"))
    api(project(":agent-session-models"))
    api(project(":provider-catalog"))
    api(project(":settings-contract"))
    api(project(":environment-protocol"))
    api(project(":openai-models"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlin.logging)
}
