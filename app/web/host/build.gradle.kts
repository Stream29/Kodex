import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.konan.target.Family

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-host")
    id("kodex.kmp-tests")
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    targets.withType<KotlinNativeTarget>().configureEach {
        compilations.getByName("main").cinterops.create("desktopPlatform") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/desktop_platform.def"))
        }
        if (konanTarget.family == Family.OSX) {
            compilations.getByName("main").cinterops.create("desktopCurl") {
                definitionFile.set(project.file("src/nativeInterop/cinterop/desktop_curl.def"))
            }
        }
        if (konanTarget.family == Family.MINGW) {
            binaries.all { linkerOpts("-lbcrypt") }
        }
    }
    sourceSets {
        named("specMain").dependencies {
            api(libs.kotlinx.coroutines.core)
            api(project(":utils-local-storage"))
        }
        commonMain.dependencies {
            implementation(project(":app-rpc-protocol"))
            implementation(project(":env-control-protocol"))
            implementation(project(":utils-kauri"))
            implementation(project(":utils-external-url"))
            implementation(project(":utils-ktor-client-ext"))
            implementation(project(":utils-process-client"))
            implementation(project(":utils-kotlinx-io-coroutines"))
            implementation(project(":utils-os-environment"))
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.io.core)
            implementation(libs.kotlincrypto.sha2)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.server.core)
            implementation(libs.ktor.server.cio)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
        }
        val desktopCurlMain = create("desktopCurlMain") {
            dependsOn(nativeMain.get())
        }
        linuxMain { dependsOn(desktopCurlMain) }
        macosArm64Main { dependsOn(desktopCurlMain) }
        nativeTest.dependencies {
            implementation(project(":rpc-client"))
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
