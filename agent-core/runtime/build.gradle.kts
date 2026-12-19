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
    api(project(":eventbus-contract"))
    api(project(":agent-core-runtime-contract"))
    api(project(":agent-core-context-settings"))
    api(project(":agent-core-state"))
    api(project(":agent-core-turn"))
    implementation(project(":agent-core-context"))
    implementation(project(":agent-core-execution"))
    api(project(":agent-core-storage"))
    api(project(":openai-client"))
    api(project(":openai-model-catalog"))
    api(project(":openai-models"))
    implementation(project(":tool-await-event"))
    api(project(":tool-core"))
    api(project(":tool-spawn-terminal-contract"))
    implementation(project(":utils-coroutines"))
    implementation(project(":utils-logging-backend-scope"))
    implementation(libs.kotlin.logging)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.io.core)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(project(":agent-core-execution-test"))
    testImplementation(project(":agent-core-turn-in-memory"))
    testImplementation(project(":utils-test-model-dsl"))
}
