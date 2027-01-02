plugins {
    id("kodex.jvm")
    id("kodex.jvm-tests")
}

dependencies {
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kaml)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.postgresql)
    implementation(libs.lettuce.core)
}

fun registerRunner(name: String, main: String) = tasks.register<JavaExec>(name) {
    group = "verification"
    mainClass.set("io.github.stream29.kodex.integrationtest.$main")
    classpath = sourceSets.main.get().runtimeClasspath
    workingDir = rootProject.projectDir
    outputs.upToDateWhen { false }
}

registerRunner("static2A", "StaticKt")
registerRunner("layer1", "LocalKt")
