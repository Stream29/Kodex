package io.github.stream29.kodex.lint

import com.intellij.openapi.util.Key
import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.FileProcessListener
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtNamedDeclaration

private val moduleImplDeclarations = Key.create<Set<String>>("Kodex.moduleImplDeclarations")

/** Each Gradle analysis supplies one module. Index before Detekt dispatches its file visitors. */
class ModuleImplDeclarations : FileProcessListener {
    override val id: String = "ModuleImplDeclarations"

    override fun onStart(files: List<KtFile>) {
        val declarations = files.asSequence()
            .filter { "impl" in it.packageFqName.pathSegments().map { segment -> segment.asString() } }
            .flatMap { file ->
                file.declarations.asSequence().filterIsInstance<KtNamedDeclaration>().mapNotNull {
                    it.fqName?.asString()
                }
            }
            .toSet()
        files.forEach { it.putUserData(moduleImplDeclarations, declarations) }
    }
}

class CrossModuleImplImport(config: Config) : Rule(
    config,
    "Import another module's contract or factory rather than its implementation.",
) {
    private val compositionRootImports: List<String> by config(emptyList())

    override fun visitImportDirective(importDirective: KtImportDirective) {
        val imported = importDirective.importPath ?: return
        val segments = imported.fqName.pathSegments().map { it.asString() }
        val packageSegments = if (imported.isAllUnder) segments else segments.dropLast(1)
        if ("impl" !in packageSegments) return

        val file = importDirective.containingKtFile
        val symbol = imported.fqName.asString() + if (imported.isAllUnder) ".*" else ""
        val location = file.virtualFilePath.replace('\\', '/')
        if (compositionRootImports.any { entry ->
                val path = entry.substringBefore('|')
                entry.substringAfter('|') == symbol && (location == path || location.endsWith("/$path"))
            }
        ) return

        // Star imports cannot establish local ownership when multiple modules share a package.
        val local = file.getUserData(moduleImplDeclarations).orEmpty()
        if (!imported.isAllUnder && segments.indices.any { segments.take(it + 1).joinToString(".") in local }) return
        val entity = Entity.from(importDirective)
        report(Finding(Entity(symbol, entity.location, importDirective), "Import '$symbol' through a contract or factory."))
    }
}
