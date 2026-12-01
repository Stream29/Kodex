plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":utils-mq"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.rabbitmq.amqp.client)
    implementation(libs.kotlin.logging)
    testImplementation(project(":utils-mq-test"))
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.slf4j.simple)
}

val rabbitMqTestEnvNames = listOf(
    "KODEX_TEST_RABBITMQ_URI",
    "KODEX_TEST_RABBITMQ_AMQPS_URI",
    "KODEX_TEST_RABBITMQ_CA_CERT",
    "KODEX_TEST_RABBITMQ_WRONG_CA_CERT",
    "KODEX_TEST_RABBITMQ_CONTAINER",
)

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    for (envName in rabbitMqTestEnvNames) {
        providers.environmentVariable(envName).orNull?.let { value ->
            environment(envName, value)
        }
    }
}
