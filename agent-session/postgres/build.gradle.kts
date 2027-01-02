plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":agent-session-contract"))
    api(project(":agent-session-models"))
    api(project(":agent-core-storage-postgres"))
    api(project(":agent-core-turn"))
    api(project(":utils-kotlinx-io-coroutines"))
    api(project(":utils-redis"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlin.logging)
    api(project(":agent-core-runtime-contract"))
    implementation(project(":eventing-contract"))
    implementation(project(":eventing-postgres"))
    implementation(project(":openai-json-codec"))
    implementation(project(":utils-coroutines"))
    implementation(project(":utils-rpc-exception"))
}
