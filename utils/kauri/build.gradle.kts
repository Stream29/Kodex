import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-host")
}

kotlin {
    targets.withType<KotlinNativeTarget>().configureEach {
        when (name) {
            "macosArm64" -> binaries.all { linkerOpts("-framework", "AppKit", "-framework", "WebKit") }
            "mingwX64" -> {
                compilations["main"].cinterops.create("windowsWebView2") {
                    definitionFile.set(project.file("src/nativeInterop/windows/webview2.def"))
                    compilerOpts("-I${project.file("src/nativeInterop/windows").absolutePath}")
                    tasks.named(interopProcessingTaskName) {
                        inputs.files(
                            layout.projectDirectory.file("src/nativeInterop/windows/WebView2.h"),
                            layout.projectDirectory.file("src/nativeInterop/windows/EventToken.h"),
                        )
                    }
                }
                binaries.all { linkerOpts("-lole32", "-luser32") }
            }
            "linuxX64", "linuxArm64" -> compilations["main"].cinterops.create("linuxGtk") {
                definitionFile.set(project.file("src/nativeInterop/linux/kauri_gtk.def"))
                compilerOpts("-I${project.file("src/nativeInterop/linux").absolutePath}")
                tasks.named(interopProcessingTaskName) {
                    inputs.file(layout.projectDirectory.file("src/nativeInterop/linux/kauri_gtk.h"))
                }
            }
        }
    }
    sourceSets {
        commonTest.dependencies { implementation(kotlin("test")) }
        val posixTest = create("posixTest") { dependsOn(getByName("nativeTest")) }
        getByName("linuxX64Test").dependsOn(posixTest)
        getByName("linuxArm64Test").dependsOn(posixTest)
        getByName("macosArm64Test").dependsOn(posixTest)
    }
}
