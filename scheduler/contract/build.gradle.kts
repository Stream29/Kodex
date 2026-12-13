plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(libs.kotlinx.datetime)
        }
        val fixedOffsetMain = create("fixedOffsetMain") {
            dependsOn(commonMain.get())
        }
        named("nativeMain") { dependsOn(fixedOffsetMain) }
        wasmJsMain.get().dependsOn(fixedOffsetMain)
    }
}
