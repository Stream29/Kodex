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
            api(project(":rpc-connection"))
            api(project(":rpc-client"))
        }
        commonMain.dependencies {
            implementation(libs.ktor.client.js)
            implementation(libs.kotlinx.serialization.json)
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
