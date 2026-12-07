plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":acp-contract"))
    api(project(":env-control-protocol"))
    api(project(":utils-redis"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    implementation(libs.postgresql)
    implementation(libs.hikaricp)
    implementation(libs.kotlin.logging)
    implementation(project(":agent-context"))
    implementation(project(":agent-storage-postgres"))
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.slf4j.simple)
}

tasks.withType<Test>().configureEach {
    for (key in listOf("HOST", "PORT", "DB", "USER", "PASSWORD", "RO_USER", "RO_PASSWORD")) {
        val name = "KODEX_TEST_PG_$key"
        inputs.property(name, providers.environmentVariable(name).orElse(""))
    }
}
