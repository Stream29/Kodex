plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(libs.lettuce.core)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlin.logging)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.slf4j.simple)
}

val redisIntegrationSuites = listOf("*redisTurnWakeupsTest*")
tasks.test {
    selectTestBalloonCases(exclude = redisIntegrationSuites)
}
registerJvmTestSlice("storageIntegrationTest", "Runs Redis utility tests that require a Redis server.")
    .configure { selectTestBalloonCases(include = redisIntegrationSuites) }

val redisTestEnvNames = listOf(
    "KODEX_TEST_REDIS_URI",
    "KODEX_TEST_REDIS_PASSWORD",
    "KODEX_TEST_REDIS_TLS_URI",
    "KODEX_TEST_REDIS_TLS_PASSWORD",
    "KODEX_TEST_REDIS_TLS_CA_PATH",
    "KODEX_TEST_REDIS_TLS_WRONG_CA_PATH",
)

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    for (envName in redisTestEnvNames) {
        providers.environmentVariable(envName).orNull?.let { value ->
            environment(envName, value)
        }
    }
}
