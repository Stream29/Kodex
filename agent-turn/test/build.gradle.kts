plugins {
    id("kodex.spec-api-module")
    id("kodex.kmp-spec-impl")
    id("kodex.kmp-jvm-only")
}

kotlin {
    sourceSets {
        named("specMain").dependencies {
            api(project(":agent-turn-contract"))
        }
    }
}
