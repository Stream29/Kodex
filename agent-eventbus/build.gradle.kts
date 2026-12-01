plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":agent-session-contract"))
    api(project(":agent-turn-contract"))
    api(project(":openai-models"))
    api(project(":tool-request-user-input"))
    api(project(":utils-mq"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.core)
    implementation(project(":agent-turn-core"))
    implementation(libs.kotlinx.serialization.json)
    testImplementation(project(":agent-session-test"))
    testImplementation(project(":agent-turn-in-memory"))
    testImplementation(project(":openai-client-test"))
    testImplementation(project(":openai-json-codec"))
    testImplementation(project(":tool-await-event"))
    testImplementation(project(":tool-unified-exec-contract"))
    testImplementation(project(":utils-coroutines"))
    testImplementation(libs.kotlinx.coroutines.test)
}
