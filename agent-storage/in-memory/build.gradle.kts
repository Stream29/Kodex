plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":agent-storage-core"))
        }
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest {
            kotlin.srcDir("../core/src/storageContractTestFixtures/kotlin")
            dependencies {
                implementation(libs.kotlinx.coroutines.test)
                implementation(project(":utils-test-model-dsl"))
            }
        }
    }
}
