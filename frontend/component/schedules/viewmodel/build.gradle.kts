plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":rpc-protocol"))
            api(project(":agent-schedule-contract"))
            api(project(":frontend-component-session-catalog-viewmodel"))
            api(libs.kotlinx.coroutines.core)
        }
        commonMain.dependencies {
            implementation(project(":scheduler-contract"))
            implementation(libs.kotlinx.datetime)
        }
    }
}
