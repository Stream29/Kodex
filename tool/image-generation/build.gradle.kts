plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":openai-models"))
    api(project(":rpc-models"))
    api(project(":openai-client"))
    api(project(":utils-images"))
    implementation(project(":tool-read-media"))
    api(project(":utils-kotlinx-io-coroutines"))
    testImplementation(libs.kotlinx.coroutines.core)
    testImplementation(project(":openai-client-test"))
}
