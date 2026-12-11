plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":agent-state-contract"))
    api(project(":agent-context-settings"))
    api(project(":agent-storage-core"))
    api(project(":openai-client"))
    api(project(":openai-model-catalog"))
    api(libs.kotlinx.coroutines.core)
    implementation(project(":agent-context"))
    implementation(project(":tool-apply-patch"))
    implementation(project(":tool-await-event"))
    implementation(project(":tool-intent-name"))
    implementation(project(":tool-read-media"))
    implementation(project(":tool-plan"))
    implementation(project(":tool-unified-exec"))
    implementation(project(":openai-json-codec"))
    implementation(project(":utils-coroutines"))
    testImplementation(project(":agent-context"))
    testImplementation(project(":agent-turn-in-memory"))
    testImplementation(project(":agent-storage-core"))
    testImplementation(project(":agent-storage-in-memory"))
    testImplementation(project(":openai-client-test"))
    testImplementation(project(":utils-kotlinx-io-coroutines"))
    testImplementation(project(":utils-test-model-dsl"))
}
