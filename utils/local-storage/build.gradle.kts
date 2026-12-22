plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-shared")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(libs.kotlinx.coroutines.core)
        }
        commonMain.dependencies {
            implementation(project(":utils-sqlite"))
        }
        jvmMain.dependencies {
            implementation(project(":utils-os-environment"))
        }
        nativeMain.dependencies {
            implementation(project(":utils-os-environment"))
        }
    }
}
