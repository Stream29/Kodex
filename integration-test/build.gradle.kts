plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    testImplementation(project(":app-rpc-protocol"))
    testImplementation(project(":agent-runtime-composition"))
    testImplementation(project(":agent-state-core"))
    testImplementation(project(":agent-state-test"))
    testImplementation(project(":agent-storage-core"))
    testImplementation(project(":agent-turn-in-memory"))
    testImplementation(project(":openai-client"))
    testImplementation(project(":openai-client-test"))
    testImplementation(project(":openai-json-codec"))
    testImplementation(project(":openai-model-catalog"))
    testImplementation(project(":rpc-server"))
    testImplementation(project(":tool-image-generation"))
    testImplementation(project(":tool-read-media"))
    testImplementation(project(":utils-coroutines"))
    testImplementation(project(":utils-kotlinx-io-coroutines"))
    testImplementation(project(":utils-os-environment"))
    testImplementation(project(":utils-shell-client-system"))
    testImplementation(libs.kotlin.logging)
    testImplementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.client.core)
}
