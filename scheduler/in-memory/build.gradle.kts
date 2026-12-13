plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":scheduler-contract"))
        }
        jvmMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlin.logging)
        }
        jvmTest {
            kotlin.srcDir("src/schedulerContractTestFixtures/kotlin")
            dependencies {
                implementation(libs.kotlinx.coroutines.test)
                runtimeOnly(libs.slf4j.simple)
            }
        }
    }
}
