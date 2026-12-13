import org.gradle.api.artifacts.VersionCatalogsExtension

plugins {
    kotlin("multiplatform")
}

configureCoordinates()
configureComposeWasmUi()
configureWasmNodeCommand()
val kotlinVersion = extensions.getByType<VersionCatalogsExtension>()
    .named("libs").findVersion("kotlin").get().requiredVersion
kotlin {
    configureCompiler()
    configureBrowserTarget()
    configureWasmBrowserKarma(project)
    sourceSets.named("specMain").dependencies {
        api("org.jetbrains.kotlin:kotlin-stdlib:$kotlinVersion")
    }
}
