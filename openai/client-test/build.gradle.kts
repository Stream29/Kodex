plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":openai-client"))
    api(project(":openai-models"))
    api(libs.kotlinx.coroutines.core)
    implementation(project(":openai-json-codec"))
    testImplementation(libs.kotlinx.coroutines.test)
}
