plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":mcp-backend"))
    api(project(":mcp-contract"))
    api(project(":environment-protocol"))
    api(project(":openai-models"))
    implementation(project(":utils-coroutines"))
    implementation(libs.kotlin.logging)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.schema.json)
}
