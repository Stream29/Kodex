import org.gradle.api.Plugin
import org.gradle.api.Project

class SpecApiModulePlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        val check = tasks.register("checkSpecApiModule")
        val report = tasks.register("reportSpecApiModule")
        fun wire(strict: Boolean) {
            pluginManager.apply(SpecApiPlugin::class.java)
            check.configure {
                if (strict) dependsOn("checkSpecApiModuleAnalysis")
                else onlyIf("Existing JVM implementation imports must be migrated before strict enforcement") { false }
            }
            report.configure { dependsOn("normalizeSpecApiModuleReport") }
        }
        pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") { wire(strict = true) }
        pluginManager.withPlugin("org.jetbrains.kotlin.jvm") { wire(strict = path !in jvmReportOnlyModules) }
    }
}

private val jvmReportOnlyModules = setOf(":acp-backend", ":agent-core-execution", ":app-cloud-backend", ":rpc-server")
