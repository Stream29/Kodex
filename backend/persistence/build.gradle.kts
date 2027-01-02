import org.gradle.api.file.DuplicatesStrategy
import org.gradle.language.jvm.tasks.ProcessResources

plugins {
    id("kodex.jvm")
    alias(libs.plugins.kotlin.serialization)
}

val releaseVersion = kodexReleaseVersion
val maintenanceToEntriesSnapshot = kodexMaintenanceToEntriesSnapshot()
val generateKodexPersistenceVersions = tasks.register<GenerateKodexPersistenceVersions>(
    "generateKodexPersistenceVersions",
) {
    applicationVersion.set(releaseVersion)
    trackedToEntryNames.set(kodexMaintenanceToEntryNames(maintenanceToEntriesSnapshot))
    trackedToEntryDescriptors.set(maintenanceToEntriesSnapshot)
    edgeFiles.from(
        objects.fileTree().from(layout.settingsDirectory.dir("scripts/maintenance")).matching {
            include("to-*/edge.sql")
        },
    )
    kotlinOutputDirectory.set(layout.buildDirectory.dir("generated/persistence-version/kotlin"))
    resourceOutputDirectory.set(layout.buildDirectory.dir("generated/persistence-version/resources"))
}

kotlin.sourceSets.named("main") {
    kotlin.srcDir(generateKodexPersistenceVersions.flatMap { it.kotlinOutputDirectory })
}

sourceSets.named("main") {
    resources.srcDir(generateKodexPersistenceVersions.flatMap { it.resourceOutputDirectory })
}

tasks.named<ProcessResources>("processResources") {
    filesMatching("kodex-postgres-version.txt") {
        duplicatesStrategy = DuplicatesStrategy.FAIL
    }
}

dependencies {
    api(project(":acp-backend"))
    api(project(":acp-contract"))
    api(project(":admin-contract"))
    api(project(":agent-core-runtime-contract"))
    api(project(":agent-core-storage-postgres"))
    api(project(":agent-core-turn"))
    api(project(":agent-core-turn-redis"))
    api(project(":agent-core-turn-watchdog"))
    api(project(":agent-schedule"))
    api(project(":agent-schedule-contract"))
    implementation(project(":agent-schedule-postgres"))
    implementation(project(":agent-session"))
    api(project(":agent-session-contract"))
    api(project(":agent-session-postgres"))
    implementation(project(":rpc-protocol"))
    api(project(":auth"))
    api(project(":environment-host"))
    api(project(":environment-protocol"))
    api(project(":eventing-contract"))
    api(project(":eventing-postgres"))
    api(project(":mcp-backend"))
    api(project(":mcp-cloud"))
    api(project(":provider"))
    api(project(":rpc-routes"))
    implementation(project(":scheduler-contract"))
    implementation(project(":scheduler-postgres"))
    api(project(":shell"))
    api(project(":terminal"))
    api(project(":utils-redis"))
    implementation(project(":agent-core-state"))
    implementation(project(":agent-core-storage"))
    implementation(project(":agent-core-context-settings"))
    implementation(project(":openai-json-codec"))
    implementation(project(":openai-client"))
    implementation(project(":openai-models"))
    implementation(project(":tool-intent-name"))
    implementation(project(":tool-spawn-terminal-contract"))
    implementation(project(":utils-coroutines"))
    implementation(project(":utils-shell-client"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    implementation(libs.kotlin.logging)
    implementation(libs.ktor.http)
    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)
    implementation(libs.postgresql)
    implementation(libs.lettuce.core)
}
