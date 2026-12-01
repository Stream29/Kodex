plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    api(project(":openai-account-usage"))
    api(project(":openai-client"))
    implementation(project(":openai-models"))
}
