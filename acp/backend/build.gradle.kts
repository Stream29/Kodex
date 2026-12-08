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
    inputs.property("KODEX_TEST_REDIS_URI", providers.environmentVariable("KODEX_TEST_REDIS_URI").orElse(""))
    inputs.files(
        layout.projectDirectory.file("../../scripts/maintenance/acp-control-queue-and-stopped.sql"),
        layout.projectDirectory.file("../../scripts/maintenance/test-acp-control-queue-and-stopped.sh"),
        layout.projectDirectory.file("../../scripts/maintenance/sessions-manually-renamed.sql"),
        layout.projectDirectory.file("../../scripts/maintenance/test-sessions-manually-renamed.sh"),
    ).withPathSensitivity(PathSensitivity.RELATIVE)
}
