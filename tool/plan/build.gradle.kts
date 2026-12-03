plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":openai-models"))
    api(project(":tool-core"))
    api(project(":agent-state-contract"))
    api(libs.kotlinx.schema.json)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(project(":agent-state-core"))
    testImplementation(project(":agent-state-test"))
    testImplementation(project(":agent-storage-core"))
    testImplementation(project(":agent-turn-in-memory"))
    testImplementation(project(":openai-client-test"))
    testImplementation(project(":openai-json-codec"))
    testImplementation(project(":utils-coroutines"))
}
