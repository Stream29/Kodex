plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(libs.clikt.core)
    api(project(":app-rpc-protocol"))
    api(project(":rpc-models"))
    api(project(":eventbus-contract"))
    api(project(":agent-core-runtime-contract"))
    api(project(":agent-core-storage"))
    api(project(":agent-session"))
    api(project(":agent-schedule-contract"))
    api(project(":acp-contract"))
    api(project(":mcp-contract"))
    api(project(":environment-host"))
    api(project(":terminal"))
    api(project(":auth"))
    api(project(":eventbus-postgres"))
    api(project(":tool-request-user-input-backend"))
    implementation(project(":utils-images"))
    implementation(project(":utils-rpc-exception"))
    implementation(project(":openai-model-catalog"))
    api(libs.ktor.http)
    implementation(libs.kotlinx.schema.json)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlin.logging)
}
