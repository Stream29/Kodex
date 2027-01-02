plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
    id("kodex.jvm-tests")
}

dependencies {
    api(project(":auth-contract"))
    implementation(project(":utils-coroutines"))
    implementation(project(":utils-diagnostics"))
    api(project(":tool-spawn-terminal-contract"))
    api(project(":agent-core-identity"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlin.logging)
    implementation(project(":utils-rpc-exception"))
    implementation(project(":utils-coroutines"))
    // The 1.80 POM requests bcutil [1.80,1.81), forcing a metadata lookup on every cold CI runner.
    implementation(libs.bcpkix.jdk18on) {
        exclude(group = "org.bouncycastle", module = "bcutil-jdk18on")
    }
    implementation(libs.bcutil.jdk18on)
    implementation(libs.bcprov.jdk18on)
    implementation(libs.webauthn4j.core)
}
