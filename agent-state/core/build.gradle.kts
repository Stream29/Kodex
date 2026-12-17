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
    implementation(project(":tool-read-media"))
    implementation(project(":tool-plan"))
    implementation(project(":tool-spawn-terminal"))
    implementation(project(":openai-json-codec"))
    implementation(project(":utils-coroutines"))
    testImplementation(project(":agent-turn-in-memory"))
    testImplementation(project(":agent-state-test"))
    testImplementation(project(":utils-test-model-dsl"))
}
