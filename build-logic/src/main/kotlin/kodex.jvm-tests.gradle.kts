import org.gradle.api.artifacts.VersionCatalogsExtension

plugins {
    kotlin("jvm")
    id("de.infix.testBalloon")
}

val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")

dependencies {
    testImplementation(kotlin("test"))
    testImplementation(libs.findLibrary("test-balloon-framework-core").get())
}

tasks.test {
    useJUnitPlatform()
}

configureSafeJvmTestExecution()
