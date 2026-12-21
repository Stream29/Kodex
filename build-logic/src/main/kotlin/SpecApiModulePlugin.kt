import org.gradle.api.Plugin
import org.gradle.api.Project

class SpecApiModulePlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        val check = tasks.register("checkSpecApiModule")
        val report = tasks.register("reportSpecApiModule")
        fun wire(strictSpecApi: Boolean) {
            pluginManager.apply(SpecApiPlugin::class.java)
            check.configure {
                dependsOn("checkTestBoundaryAnalysis")
                if (strictSpecApi) dependsOn("checkSpecApiModuleAnalysis")
            }
            report.configure { dependsOn("normalizeSpecApiModuleReport") }
        }
        pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") { wire(strictSpecApi = true) }
        pluginManager.withPlugin("org.jetbrains.kotlin.jvm") { wire(strictSpecApi = path !in jvmReportOnlyModules) }
    }
}

private val jvmReportOnlyModules = setOf(":acp-backend", ":agent-core-execution", ":app-cloud-backend")
