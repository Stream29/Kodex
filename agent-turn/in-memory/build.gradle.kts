plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-jvm-only")
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":agent-turn-contract"))
        }
        commonTest.dependencies {
            implementation(project(":agent-turn-test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
