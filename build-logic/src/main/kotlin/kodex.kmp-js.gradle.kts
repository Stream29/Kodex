import org.gradle.api.artifacts.VersionCatalogsExtension
import org.jetbrains.kotlin.gradle.dsl.JsModuleKind

plugins {
    kotlin("multiplatform")
}

configureJsNodeCommand()
val kotlinVersion = extensions.getByType<VersionCatalogsExtension>()
    .named("libs").findVersion("kotlin").get().requiredVersion

kotlin {
    js {
        nodejs()
        compilerOptions {
            target.set("es2015")
            moduleKind.set(JsModuleKind.MODULE_COMMONJS)
        }
    }
    sourceSets.named("specMain").dependencies {
        api("org.jetbrains.kotlin:kotlin-stdlib:$kotlinVersion")
    }
}
