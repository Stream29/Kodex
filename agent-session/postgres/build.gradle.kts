plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":agent-session-contract"))
    api(project(":agent-storage-postgres"))
    api(project(":agent-turn-contract"))
    api(project(":utils-kotlinx-io-coroutines"))
    api(project(":utils-redis"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlin.logging)
    api(project(":agent-runtime-composition"))
    implementation(project(":agent-eventbus"))
    implementation(project(":openai-json-codec"))
    implementation(project(":utils-coroutines"))
    implementation(project(":utils-rpc-exception"))
    implementation(libs.postgresql)
    implementation(libs.hikaricp)
}
