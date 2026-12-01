plugins {
    `java-library`
    kotlin("jvm")
}

pluginManager.apply(SpecApiModulePlugin::class.java)
configureCoordinates()

kotlin {
    explicitApi()
    jvmToolchain(25)

    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}

tasks.register("jvmTest") {
    group = "verification"
    dependsOn(tasks.named("test"))
}
