plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
    application
}
application { mainClass = "io.github.stream29.kodex.ops.MainKt" }
tasks.named<JavaExec>("run") { workingDir = rootProject.projectDir }
dependencies {
    listOf(libs.kotlinx.serialization.json, libs.zstd.jni).forEach { implementation(it) }
}
