import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.kotlin.dsl.kotlin
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinHierarchyTemplate
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest

internal fun Project.configureCoordinates() {
    group = "io.github.stream29"
    // Keep Gradle's default, stable version for internal project dependencies.
    // Release metadata is supplied separately by kodexReleaseVersion.
}

internal fun KotlinMultiplatformExtension.configureCompiler() {
    explicitApi()
    jvmToolchain(25)

    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}

internal fun KotlinMultiplatformExtension.configureDesktopTargets() {
    linuxX64()
    linuxArm64()
    macosArm64()
    mingwX64 {
        binaries.all {
            linkerOpts("-lole32")
        }
    }
}

internal fun KotlinMultiplatformExtension.configureJvmBackendTarget() {
    jvm()
}

@OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
internal fun KotlinMultiplatformExtension.configureFrontendTargets() {
    configureDesktopTargets()
    configureBrowserTarget()
}

@OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
internal fun KotlinMultiplatformExtension.configureBrowserTarget() {
    wasmJs {
        browser()
        binaries.library()
    }
}

@OptIn(ExperimentalKotlinGradlePluginApi::class)
internal fun KotlinMultiplatformExtension.configureMosaicHierarchy() {
    applyHierarchyTemplate(KotlinHierarchyTemplate.default) {
        common {
            group("mosaic") {
                withLinuxX64()
                withLinuxArm64()
                withMacosArm64()
                withMingwX64()
            }
        }
    }
}

internal fun KotlinMultiplatformExtension.configureCommonTests(project: Project) {
    val libs = project.extensions.getByType(VersionCatalogsExtension::class.java).named("libs")
    sourceSets.getByName("commonTest").dependencies {
        implementation(project.dependencies.kotlin("test"))
        implementation(libs.findLibrary("test-balloon-framework-core").get())
    }
    project.tasks.withType(KotlinNativeTest::class.java).configureEach {
        // Do not read the task environment: SwiftPM contributes task-backed providers.
        environment(
            "TMPDIR",
            project.providers.environmentVariable("TMPDIR").orNull
                ?.takeIf(String::isNotBlank)
                ?: System.getProperty("java.io.tmpdir"),
        )
    }
}
