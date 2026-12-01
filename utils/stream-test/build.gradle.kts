plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":utils-stream"))
    api(libs.kotlinx.coroutines.core)
    api(libs.test.balloon.framework.core)
    implementation(kotlin("test"))
    implementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.kotlinx.coroutines.test)
}
