plugins {
    id("kodex.jvm")
    alias(libs.plugins.shadow)
    id("kodex.jvm-tests")
}
dependencies {
    implementation(libs.lettuce.core)
}
tasks.shadowJar {
    archiveFileName.set("probe-all.jar")
    mergeServiceFiles()
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    manifest { attributes("Main-Class" to "io.github.stream29.kodex.probe.ProbeKt") }
}
