plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    testImplementation(project(":agent-runtime-composition"))
    testImplementation(project(":agent-state-core"))
    testImplementation(project(":agent-state-test"))
    testImplementation(project(":agent-storage-core"))
    testImplementation(project(":openai-client"))
    testImplementation(project(":openai-client-test"))
    testImplementation(project(":openai-codex-cli-storage"))
    testImplementation(project(":openai-json-codec"))
    testImplementation(project(":openai-model-catalog"))
    testImplementation(project(":tool-image-generation"))
    testImplementation(project(":tool-read-media"))
    testImplementation(project(":tool-web-run"))
    testImplementation(project(":utils-coroutines"))
    testImplementation(project(":utils-kotlinx-io-coroutines"))
    testImplementation(project(":utils-logging-backend-file"))
    testImplementation(project(":utils-logging-backend-scope"))
    testImplementation(project(":utils-os-environment"))
    testImplementation(project(":utils-shell-client-system"))
    testImplementation(libs.kotlin.logging)
    testImplementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.client.core)
}
