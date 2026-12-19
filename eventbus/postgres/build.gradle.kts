plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":eventbus-contract"))
    api(project(":scheduler-postgres"))
    api(libs.exposed.core)
    api(libs.exposed.jdbc)
    api(libs.exposed.kotlin.datetime)
    implementation(libs.postgresql)
    implementation(libs.kotlin.logging)
}
