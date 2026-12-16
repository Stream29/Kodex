plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":openai-models"))
    api(project(":rpc-models"))
    api(project(":openai-client"))
    implementation(project(":utils-images"))
    testImplementation(libs.kotlinx.coroutines.core)
    testImplementation(project(":openai-client-test"))
}
