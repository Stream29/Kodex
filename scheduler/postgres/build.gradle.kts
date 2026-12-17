plugins {
    id("kodex.jvm")
}

kotlin.sourceSets.named("main") {
    kotlin.srcDir("src/specMain/kotlin")
}

dependencies {
    api(project(":scheduler-contract"))
    api(libs.exposed.jdbc)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.hikaricp)
    implementation(libs.postgresql)
    implementation(libs.kotlin.logging)
}
