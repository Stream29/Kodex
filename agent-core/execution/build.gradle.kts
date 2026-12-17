plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

kotlin.sourceSets.named("main") {
    // Keep protocol implementations in the same compilation as their shared execution helpers.
    kotlin.srcDir(layout.projectDirectory.dir("../providers/responses/src/main/kotlin"))
    kotlin.srcDir(layout.projectDirectory.dir("../providers/gemini/src/main/kotlin"))
}

dependencies {
    api(project(":agent-core-state"))
    api(project(":agent-core-context-settings"))
    api(project(":agent-core-storage"))
    api(project(":openai-client"))
    api(project(":openai-model-catalog"))
    api(libs.kotlinx.coroutines.core)
    implementation(project(":agent-core-context"))
    implementation(project(":tool-apply-patch"))
    implementation(project(":tool-await-event"))
    implementation(project(":tool-read-media"))
    implementation(project(":tool-plan"))
    implementation(project(":tool-spawn-terminal"))
    implementation(project(":openai-json-codec"))
    implementation(project(":utils-coroutines"))
    testImplementation(project(":agent-core-turn-in-memory"))
    testImplementation(project(":agent-core-execution-test"))
    testImplementation(project(":utils-test-model-dsl"))
}
