import org.gradle.api.Plugin
import org.gradle.api.Project

class SpecApiModulePlugin : Plugin<Project> {
    override fun apply(target: Project): Unit = with(target) {
        // During the cutover, legacy project IDs still run the existing lint tasks.
        if (path in ArchitectureRegistry.byId) pluginManager.apply(ArchitecturePlugin::class.java)
        val check = tasks.register("checkSpecApiModule")
        val report = tasks.register("reportSpecApiModule")
        fun wire() {
            pluginManager.apply(SpecApiPlugin::class.java)
            check.configure {
                dependsOn("checkTestBoundaryAnalysis")
                dependsOn("checkSpecApiModuleAnalysis", "checkForbiddenInfraImport")
            }
            report.configure { dependsOn("normalizeSpecApiModuleReport") }
        }
        pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") { wire() }
        pluginManager.withPlugin("org.jetbrains.kotlin.jvm") { wire() }
    }
}
