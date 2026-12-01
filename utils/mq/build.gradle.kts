plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    testImplementation(libs.kotlinx.coroutines.test)
}
