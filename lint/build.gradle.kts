plugins {
    alias(libs.plugins.kotlin.jvm.lint)
}

group = "io.github.stream29.kodex"
version = "1.0"

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    compileOnly(libs.detekt.api)
    testImplementation(libs.detekt.test)
    testImplementation(gradleTestKit())
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "256m"
    dependsOn(tasks.jar)
    systemProperty("kodex.root", layout.projectDirectory.dir("..").asFile.absolutePath)
    systemProperty("kodex.lint.jar", tasks.jar.flatMap { it.archiveFile }.get().asFile.absolutePath)
}
