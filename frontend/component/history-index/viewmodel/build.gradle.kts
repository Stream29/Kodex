plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":frontend-component-history-viewmodel"))
            api(project(":agent-core-storage"))
            api(project(":agent-core-history"))
            api(libs.kotlinx.coroutines.core)
        }
        commonMain.dependencies {
            implementation(project(":utils-coroutines"))
            implementation(libs.kotlinx.collections.immutable)
        }
    }
}
