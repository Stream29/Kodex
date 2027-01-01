plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":scheduler-contract"))
    api(project(":utils-coroutines"))
    api(libs.exposed.jdbc)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlin.logging)
}
