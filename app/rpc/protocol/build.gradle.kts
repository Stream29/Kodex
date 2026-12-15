plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-frontend")
    id("kodex.kmp-jvm")
    id("kodex.kmp-tests")
    alias(libs.plugins.kotlin.serialization)
}

val generateBusinessWireRevision = tasks.register("generateBusinessWireRevision") {
    val revision = providers.gradleProperty("kodex.businessWireRevision").get().toInt()
    val output = layout.buildDirectory.dir("generated/businessWire/specMain")
    inputs.property("revision", revision)
    outputs.dir(output)
    doLast {
        val file = output.get().file("io/github/stream29/kodex/backend/http/BusinessWireRevision.kt").asFile
        file.parentFile.mkdirs()
        file.writeText(
            "package io.github.stream29.kodex.backend.http\n\n" +
                "public const val BusinessWireRevision: Int = $revision\n",
        )
    }
}

kotlin {
    sourceSets.named("specMain") { kotlin.srcDir(generateBusinessWireRevision) }
    sourceSets.named("specMain").dependencies {
        api(libs.kotlinx.serialization.json)
        api(project(":agent-schedule-contract"))
        api(project(":agent-storage-clean-models"))
        api(project(":env-control-protocol"))
        api(project(":openai-models"))
        api(project(":openai-account-usage"))
    }
    sourceSets.jvmTest.dependencies {
        implementation(libs.kaml)
    }
}
