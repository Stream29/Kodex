plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

kotlin.sourceSets.named("main") {
    kotlin.srcDir("src/specMain/kotlin")
}

extensions.configure<dev.detekt.gradle.extensions.DetektExtension> {
    config.from(layout.projectDirectory.file("spec-api.yml"))
}

dependencies {
    api(project(":agent-runtime-contract"))
    api(project(":agent-session-contract"))
    api(project(":agent-state-contract"))
    api(project(":agent-turn-contract"))
    implementation(project(":agent-context"))
    implementation(project(":agent-state-core"))
    implementation(project(":agent-storage-core"))
    implementation(project(":openai-model-catalog"))
    implementation(project(":openai-models"))
    implementation(project(":tool-await-event"))
    implementation(project(":tool-core"))
    implementation(project(":tool-spawn-terminal-contract"))
    implementation(project(":utils-coroutines"))
    implementation(project(":utils-logging-backend-scope"))
    implementation(libs.kotlin.logging)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.io.core)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(project(":agent-state-test"))
    testImplementation(project(":agent-turn-core"))
    testImplementation(project(":agent-turn-in-memory"))
    testImplementation(project(":agent-storage-core"))
    testImplementation(project(":openai-client-test"))
    testImplementation(project(":openai-json-codec"))
    testImplementation(project(":openai-model-catalog"))
    testImplementation(project(":tool-apply-patch"))
    testImplementation(project(":tool-plan"))
    testImplementation(project(":tool-read-media"))
    testImplementation(project(":tool-spawn-terminal"))
    testImplementation(project(":utils-coroutines"))
    testImplementation(project(":utils-kotlinx-io-coroutines"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.kotlinx.io.core)
    testImplementation(libs.kotlinx.schema.json)
    testImplementation(libs.kotlinx.serialization.json)
}
