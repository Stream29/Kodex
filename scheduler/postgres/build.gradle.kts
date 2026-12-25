plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":scheduler-contract"))
    api(libs.exposed.jdbc)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.hikaricp)
    implementation(libs.postgresql)
    implementation(libs.kotlin.logging)
}
