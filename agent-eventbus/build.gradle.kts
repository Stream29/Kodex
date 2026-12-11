plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":agent-session-contract"))
    api(project(":agent-turn-contract"))
    api(project(":openai-models"))
    api(project(":tool-request-user-input"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    api(libs.exposed.jdbc)
    implementation(project(":agent-storage-postgres"))
    testImplementation(project(":agent-storage-in-memory"))
    testImplementation(project(":agent-turn-in-memory"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.postgresql)
}

tasks.test {
    // The fast JVM lane has no database. Set the test port to include the PG suite.
    if (providers.environmentVariable("KODEX_TEST_PG_PORT").orNull.isNullOrBlank()) {
        selectTestBalloonCases(exclude = listOf("*postgresAskUserAnswerTransactionTest*"))
    }
    for (suffix in listOf("HOST", "PORT", "DB", "USER", "PASSWORD")) {
        val envName = "KODEX_TEST_PG_$suffix"
        inputs.property(envName, providers.environmentVariable(envName).orElse(""))
    }
}
