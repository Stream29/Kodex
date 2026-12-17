plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(libs.lettuce.core)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlin.logging)
}
