plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-web")
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":app-rpc-protocol"))
            api(project(":rpc-client"))
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
        }
        if (providers.gradleProperty("fhpFixtureSmoke").isPresent) {
            wasmJsTest {
                kotlin.srcDirs("../client/src/fhpSmokeTest/kotlin", "src/fhpSmokeTest/kotlin")
            }
        }
    }
}
