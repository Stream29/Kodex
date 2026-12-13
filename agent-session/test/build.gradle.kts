plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":agent-schedule-contract"))
    implementation(project(":scheduler-contract"))
    api(project(":app-rpc-protocol"))
    api(project(":agent-session-contract"))
    api(project(":agent-storage-in-memory"))
    api(project(":openai-client-test"))
    api(libs.kotlinx.coroutines.core)
    implementation(project(":agent-runtime-composition"))
    implementation(project(":agent-state-core"))
    implementation(project(":agent-state-test"))
    implementation(project(":agent-turn-in-memory"))
    implementation(project(":openai-model-catalog"))
    implementation(project(":openai-models"))
    implementation(project(":utils-rpc-exception"))
    implementation(libs.kotlinx.serialization.json)
    testImplementation(project(":utils-coroutines"))
    testImplementation(libs.kotlinx.coroutines.test)
}
