plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-tests")
    id("kodex.kmp-web")
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
}

val mermaidTestResources = configurations.create("mermaidTestResources") {
    isCanBeConsumed = false
    isCanBeResolved = true
}
dependencies {
    add(mermaidTestResources.name, project(path = ":app-web", configuration = "mermaidAssetsElements"))
}

val prepareMermaidKarma = tasks.register<Sync>("prepareMermaidKarma") {
    from(layout.settingsDirectory.dir("gradle/wasm-karma.config.d"))
    from("src/wasmJsTest/karma.config.d")
    exclude("testBalloonParameters.js")
    into(layout.buildDirectory.dir("mermaid/karma.config.d"))
}

kotlin {
    wasmJs {
        browser {
            testTask {
                useKarma {
                    useChromeHeadless()
                    useConfigDirectory(prepareMermaidKarma.get().outputs.files.singleFile)
                }
            }
        }
        compilations.named("main") {
            compileTaskProvider.configure {
                // The pinned LaTeX renderer has no public KaTeX readiness signal.
                compilerOptions.freeCompilerArgs.add("-Xwarning-level=ERROR_SUPPRESSION:disabled")
            }
        }
    }
    sourceSets {
        named("specMain").dependencies {
            api(project(":app-component-application-viewmodel"))
            api(project(":app-component-application-view"))
            api(project(":app-component-history-view"))
            api(project(":app-component-settings-view"))
            api(compose.runtime)
        }
        wasmJsMain.dependencies {
            implementation(project(":app-web-theme"))
            implementation(project(":app-component-path-picker-view"))
            implementation(project(":app-component-schedules-view"))
            implementation(project(":app-component-session-catalog-view"))
            implementation(project(":utils-external-url"))
            implementation(libs.multiplatform.markdown.core)
            implementation(libs.multiplatform.markdown.m3)
            implementation(libs.latex.renderer)
            implementation(libs.latex.fonts.katex)
            implementation(libs.latex.parser)
            implementation(libs.navigation.event)
            implementation(libs.navigation.event.compose)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.datetime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
        }
        wasmJsTest {
            resources.srcDir(mermaidTestResources)
            kotlin.srcDir("../../component/history/viewmodel/src/historyTestFixtures/kotlin")
        }
        wasmJsTest.dependencies {
            implementation(project(":agent-storage-core"))
            implementation(project(":agent-storage-in-memory"))
            implementation(project(":agent-state-contract"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.kotlinx.serialization.json)
        }
    }
}

tasks.named("wasmJsBrowserTest") {
    inputs.files(mermaidTestResources, prepareMermaidKarma)
}
