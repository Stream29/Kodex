import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.konan.target.Family

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-host")
    id("kodex.kmp-tests")
}

kotlin {
    targets.withType<KotlinNativeTarget>().configureEach {
        compilations.getByName("main").cinterops.create("desktopPlatform") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/desktop_platform.def"))
        }
        if (konanTarget.family == Family.MINGW) {
            binaries.all { linkerOpts("-lbcrypt") }
        }
    }
    sourceSets {
        named("specMain").dependencies {
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
        }
        commonMain.dependencies {
            implementation(project(":app-rpc-protocol"))
            implementation(project(":rpc-client"))
            implementation(project(":env-control-protocol"))
            implementation(project(":utils-kauri"))
            implementation(project(":utils-external-url"))
            implementation(project(":utils-ktor-client-ext"))
            implementation(project(":utils-process-client"))
            implementation(project(":utils-kotlinx-io-coroutines"))
            implementation(project(":utils-os-environment"))
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.server.core)
            implementation(libs.ktor.server.cio)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
        }
        nativeTest.dependencies {
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.cio)
            implementation(libs.ktor.client.websockets)
        }
        if (providers.gradleProperty("fhpDesktopSmoke").isPresent) {
            named("linuxX64Test") {
                kotlin.srcDir("src/fhpDesktopSmoke/kotlin")
                dependencies { implementation(project(":app-client-agent")) }
            }
        }
    }
}
