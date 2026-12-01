plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":openai-client"))
    api(project(":openai-models"))
    testImplementation(libs.kotlinx.coroutines.core)
    testImplementation(project(":openai-client-test"))
    testImplementation(project(":openai-json-codec"))
}
