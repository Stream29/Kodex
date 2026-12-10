plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":openai-models"))
    api(project(":tool-core"))
    api(libs.kotlinx.schema.json)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(project(":openai-json-codec"))
}
