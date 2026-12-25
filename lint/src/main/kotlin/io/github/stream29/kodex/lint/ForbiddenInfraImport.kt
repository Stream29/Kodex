package io.github.stream29.kodex.lint

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

/** Syntax only: dependency resolution and transitive visibility belong to architectureCheck. */
class ForbiddenInfraImport(config: Config) : Rule(config, "Use infrastructure only in its registered adapter.") {
    private val directInfra: List<String> by config(emptyList())

    override fun visitKtFile(file: KtFile) {
        val path = ForbiddenTestBoundary.normalizePath(file.virtualFilePath)
        val diagnostic = path == DIAGNOSTIC || path.endsWith("/$DIAGNOSTIC")
        file.accept(object : KtTreeVisitorVoid() {
            override fun visitPackageDirective(directive: KtPackageDirective) = Unit

            override fun visitImportDirective(importDirective: KtImportDirective) {
                val imported = importDirective.importPath ?: return
                val name = imported.fqName.asString()
                if (diagnostic && name == SQL_EXCEPTION && !imported.isAllUnder && imported.alias == null) return
                inspect(importDirective, name + if (imported.isAllUnder) ".*" else "")
            }

            override fun visitUserType(type: KtUserType) {
                if (type.parent !is KtUserType) {
                    val name = generateSequence(type) { it.qualifier }.mapNotNull { it.referencedName }
                        .toList().asReversed().joinToString(".")
                    if (diagnostic && name in setOf(SQL_EXCEPTION, "SQLException")) {
                        if (type.parent.parent !is KtIsExpression) reject(type, name, "JDBC")
                    } else inspect(type, name)
                }
                super.visitUserType(type)
            }

            override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
                // Match at the first symbol below the package, once per chain.
                val receiver = plainName(expression.receiverExpression)
                if (receiver in packages) inspect(expression, "$receiver.${expression.selectorExpression?.text}")
                super.visitDotQualifiedExpression(expression)
            }

            override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                if (!diagnostic || expression.parent is KtUserType) return
                val name = expression.getReferencedName()
                val parent = expression.parent
                val access = parent as? KtQualifiedExpression
                val assignment = access?.parent as? KtBinaryExpression
                if (name in setOf("SQLException", "setNextException", "getErrorCode", "errorCode", "iterator") ||
                    name == "nextException" && (assignment?.left === access && assignment != null &&
                        assignment.operationToken in KtTokens.ALL_ASSIGNMENTS || parent is KtCallableReferenceExpression)) {
                    reject(expression, name, "JDBC")
                }
            }
        })
    }

    private fun plainName(expression: KtExpression): String? {
        if (expression is KtNameReferenceExpression) return expression.getReferencedName()
        if (expression !is KtDotQualifiedExpression) return null
        val selector = expression.selectorExpression as? KtNameReferenceExpression ?: return null
        val receiver = plainName(expression.receiverExpression) ?: return null
        return "$receiver.${selector.getReferencedName()}"
    }

    private fun inspect(element: KtElement, name: String) {
        val cap = packages.entries.firstOrNull { name.startsWith("${it.key}.") }?.value ?: return
        if (cap !in directInfra) reject(element, name, cap)
    }

    private fun reject(element: KtElement, name: String, cap: String) {
        val base = Entity.from(element)
        report(Finding(Entity(name, base.location, element), "Forbidden direct $cap reference: $name"))
    }

    internal companion object {
        const val DIAGNOSTIC = "utils/diagnostics/src/jvmMain/kotlin/io/github/stream29/kodex/backend/http/CredentialDiagnostics.kt"
        private const val SQL_EXCEPTION = "java.sql.SQLException"
        private val packages = mapOf(
            "java.sql" to "JDBC", "javax.sql" to "JDBC", "org.jetbrains.exposed" to "JDBC",
            "org.postgresql" to "JDBC", "io.lettuce" to "REDIS", "io.ktor.server" to "KTOR_SERVER",
        )
    }
}
