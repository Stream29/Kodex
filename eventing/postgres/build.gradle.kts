plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":eventing-contract"))
    api(project(":scheduler-postgres"))
    implementation(project(":utils-coroutines"))
    api(libs.exposed.core)
    api(libs.exposed.jdbc)
    api(libs.exposed.kotlin.datetime)
    implementation(libs.postgresql)
    implementation(libs.kotlin.logging)
}
