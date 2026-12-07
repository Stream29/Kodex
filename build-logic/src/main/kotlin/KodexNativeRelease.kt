import org.gradle.api.Project
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

fun Project.publishNativeReleaseExecutables(kotlin: KotlinMultiplatformExtension) {
    kotlin.targets.withType(KotlinNativeTarget::class.java).configureEach {
        val executable = binaries.getExecutable("release").linkTaskProvider
        configurations.create("${name}ReleaseExecutableElements") {
            isCanBeConsumed = true
            isCanBeResolved = false
            outgoing.artifact(executable.flatMap { it.outputFile }) {
                builtBy(executable)
            }
        }
    }
}
