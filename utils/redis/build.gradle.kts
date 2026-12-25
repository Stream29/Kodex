plugins {
    id("kodex.jvm")
}

dependencies {
    api(libs.lettuce.core)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlin.logging)
}
