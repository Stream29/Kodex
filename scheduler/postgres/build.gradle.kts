plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

kotlin.sourceSets.named("main") {
    kotlin.srcDir("src/specMain/kotlin")
}

kotlin.sourceSets.named("test") {
    kotlin.srcDir("../in-memory/src/schedulerContractTestFixtures/kotlin")
}

dependencies {
    api(project(":scheduler-contract"))
    api(libs.exposed.jdbc)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.hikaricp)
    implementation(libs.postgresql)
    implementation(libs.kotlin.logging)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.slf4j.simple)
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    for (name in listOf("HOST", "PORT", "DB", "USER", "PASSWORD")) {
        val envName = "KODEX_TEST_PG_$name"
        providers.environmentVariable(envName).orNull?.let { environment(envName, it) }
        inputs.property(envName, providers.environmentVariable(envName).orElse(""))
    }
}
