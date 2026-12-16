plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":tool-read-media-contract"))
    api(project(":openai-models"))
    testImplementation(libs.kotlinx.serialization.json)
}
