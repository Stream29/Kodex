plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    api(project(":openai-account-usage"))
    api(project(":openai-client"))
    api(project(":openai-models"))
    testImplementation(project(":openai-client-test"))
    testImplementation(libs.kotlinx.coroutines.test)
}
