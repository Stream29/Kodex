plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-jvm-only")
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":utils-mq"))
            api(libs.kotlinx.coroutines.core)
        }
        jvmMain.dependencies {
            implementation(libs.rabbitmq.amqp.client)
            implementation(libs.kotlin.logging)
        }
        jvmTest.dependencies {
            implementation(project(":utils-mq-test"))
            implementation(libs.kotlinx.coroutines.test)
            runtimeOnly(libs.slf4j.simple)
        }
    }
}
