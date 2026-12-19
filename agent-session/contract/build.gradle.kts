plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":utils-rpc-exception"))
    api(project(":agent-core-runtime-contract"))
    api(project(":agent-core-storage"))
    api(project(":eventbus-contract"))
    api(project(":agent-core-turn"))
    api(project(":openai-models"))
    api(project(":tool-request-user-input"))
    api(libs.kotlinx.coroutines.core)
    implementation(project(":utils-coroutines"))
}
