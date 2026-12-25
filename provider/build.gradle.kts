plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":auth-contract"))
    api(project(":provider-catalog"))
    api(project(":utils-diagnostics"))
    api(project(":settings-contract"))
    api(project(":agent-core-history"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.schema.json)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlin.logging)
    api(project(":agent-core-turn"))
    api(project(":openai-models"))
    api(project(":openai-client"))
    api(project(":openai-account-usage"))
    api(project(":openai-model-catalog"))
    implementation(project(":openai-account-usage-backend"))
    implementation(project(":openai-json-codec"))
    implementation(project(":utils-coroutines"))
    implementation(project(":utils-image-inspection"))
}
