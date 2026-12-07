plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":openai-models"))
    api(libs.kotlinx.coroutines.core)
    api(project(":openai-client"))
    implementation(libs.kotlin.logging)
    testImplementation(project(":openai-client-test"))
    testImplementation(libs.kotlinx.coroutines.test)
}
