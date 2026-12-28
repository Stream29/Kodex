package io.github.stream29.kodex.lint

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtLiteralStringTemplateEntry
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression
import org.jetbrains.kotlin.psi.KtPackageDirective
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.psi.KtUserType

/**
 * Enforces the model-only testing boundary defined in `checklist/testing-architecture.md`.
 *
 * - Rule A: rejects test Kotlin files located under configured `forbiddenTestModulePrefixes`
 *   (matching `src/test/` or `src/<target>Test/` directly under each forbidden module).
 * - Rule B: rejects imports, qualified references, type references, identifiers, and string tokens
 *   that introduce E2E or external host entry points (HTTP/Jetty/ServerSocket, real PG/Redis,
 *   ComposeViewport/runComposeUiTest/DOM/Browser, Mosaic testing).
 * - Rule C: rejects direct positive assertions on known generated product wording.
 */
class ForbiddenTestBoundary(config: Config) : Rule(
    config,
    "Enforces the model-only testing boundary defined in checklist/testing-architecture.md.",
) {
    private val forbiddenTestModulePrefixes: List<String> by config(emptyList())

    private val normalizedForbiddenPrefixes: List<String> by lazy {
        forbiddenTestModulePrefixes.mapNotNull(::normalizePrefix).distinct().sortedByDescending { it.length }
    }

    override fun visitKtFile(file: KtFile) {
        val normalizedPath = normalizePath(file.virtualFilePath.ifBlank { file.name })
        val matchedPrefix = findMatchingForbiddenPrefix(normalizedPath, normalizedForbiddenPrefixes)
        if (matchedPrefix != null) {
            report(
                Finding(
                    Entity.atPackageOrFirstDecl(file),
                    "Test sources are forbidden under '$matchedPrefix'; see checklist/testing-architecture.md.",
                ),
            )
        }

        val starImportedPackages = file.importDirectives.mapNotNullTo(mutableSetOf()) { directive ->
            val importPath = directive.importPath
            if (importPath != null && importPath.isAllUnder) importPath.fqName.asString() else null
        }
        file.accept(BoundaryVisitor(starImportedPackages))
    }

    private fun reportBoundaryViolation(element: KtElement, display: String, matchedRule: String) {
        val base = Entity.from(element)
        report(
            Finding(
                Entity(display, base.location, element),
                "Forbidden E2E/host test reference '$display' (matched '$matchedRule') violates the " +
                    "model-only testing boundary; see checklist/testing-architecture.md.",
            ),
        )
    }

    private inner class BoundaryVisitor(
        private val starImportedPackages: Set<String>,
    ) : KtTreeVisitorVoid() {
        override fun visitCallExpression(expression: KtCallExpression) {
            val output = assertedProductText(expression)
            if (output != null) {
                val base = Entity.from(output)
                report(
                    Finding(
                        Entity(output.text, base.location, output),
                        "Assert the underlying model rather than generated wording; see checklist/testing-architecture.md.",
                    ),
                )
            }
            super.visitCallExpression(expression)
        }

        override fun visitPackageDirective(directive: KtPackageDirective) = Unit

        override fun visitImportDirective(importDirective: KtImportDirective) {
            val importPath = importDirective.importPath ?: return
            val fqName = importPath.fqName.asString()
            val matched = matchImport(fqName, importPath.isAllUnder)
            if (matched != null) {
                val display = fqName + if (importPath.isAllUnder) ".*" else ""
                reportBoundaryViolation(importDirective, display, matched)
            }
        }

        override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
            val chain = extractRootQualifiedNameChain(expression)
            if (chain != null) {
                val matched = matchQualifiedReference(chain)
                if (matched != null) {
                    reportBoundaryViolation(expression, chain, matched)
                }
            }
            super.visitDotQualifiedExpression(expression)
        }

        override fun visitUserType(type: KtUserType) {
            if (type.parent !is KtUserType) {
                val chain = extractUserTypeChain(type)
                if (chain != null) {
                    val matched = if ('.' in chain) {
                        matchQualifiedReference(chain)
                    } else {
                        matchUnqualifiedIdentifier(chain, starImportedPackages)
                    }
                    if (matched != null) {
                        reportBoundaryViolation(type, chain, matched)
                    }
                }
            }
            super.visitUserType(type)
        }

        override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
            if (expression !is KtOperationReferenceExpression && !isPartOfCheckedQualifiedChainOrType(expression)) {
                val name = expression.getReferencedName()
                val matched = matchUnqualifiedIdentifier(name, starImportedPackages)
                if (matched != null) {
                    reportBoundaryViolation(expression, name, matched)
                }
            }
            super.visitSimpleNameExpression(expression)
        }

        override fun visitNamedDeclaration(declaration: KtNamedDeclaration) {
            val name = declaration.name
            if (name != null) {
                val matched = matchIdentifierToken(name)
                if (matched != null) {
                    reportBoundaryViolation(declaration, name, matched)
                }
            }
            super.visitNamedDeclaration(declaration)
        }

        override fun visitStringTemplateExpression(expression: KtStringTemplateExpression) {
            val literalText = expression.entries
                .filterIsInstance<KtLiteralStringTemplateEntry>()
                .joinToString(separator = "\u0000") { it.text }
            if (literalText.isNotEmpty()) {
                for (token in FORBIDDEN_STRING_TOKENS) {
                    if (token in literalText) {
                        reportBoundaryViolation(expression, token, token)
                    }
                }
            }
            super.visitStringTemplateExpression(expression)
        }
    }

    internal companion object {
        private const val STABLE = "io.github.stream29.kodex.agentstorage.cleanmodels.stable"
        private const val CATALOG = "io.github.stream29.kodex.app.sessioncatalog.contract"
        private const val HTTP = "io.github.stream29.kodex.backend.http"

        private fun assertedProductText(call: KtCallExpression): KtExpression? {
            val name = call.calleeExpression?.text
            if (name != "assertEquals" && name != "assertContains" && name != "assertTrue") return null
            if (call.parent is KtDotQualifiedExpression || !call.containingKtFile.exposes("kotlin.test.$name")) return null
            val args = call.valueArguments
            if (args.any { it.isNamed() }) return null
            val first = args.firstOrNull()?.getArgumentExpression() ?: return null
            val second = args.getOrNull(1)?.getArgumentExpression()
            return when (name) {
                "assertEquals" -> productText(second, first) ?: productText(first, second)
                "assertContains" -> productText(first, second)
                else -> when (first) {
                    is KtBinaryExpression -> when (first.operationToken) {
                        KtTokens.IN_KEYWORD -> productText(first.right, first.left)
                        KtTokens.EQEQ -> productText(first.right, first.left) ?: productText(first.left, first.right)
                        else -> null
                    }
                    is KtDotQualifiedExpression -> {
                        val contains = first.selectorExpression as? KtCallExpression ?: return null
                        if (contains.calleeExpression?.text != "contains") return null
                        productText(first.receiverExpression, contains.valueArguments.singleOrNull()?.getArgumentExpression())
                    }
                    else -> null
                }
            }
        }

        private fun KtFile.exposes(fqn: String): Boolean {
            val name = fqn.substringAfterLast('.')
            if (declarations.any { it is KtNamedDeclaration && it.name == name }) return false
            val imports = importDirectives.filter { it.importPath?.importedName?.asString() == name }
            return if (imports.isEmpty()) packageFqName.asString() == fqn.substringBeforeLast('.')
            else imports.singleOrNull()?.importedFqName?.asString() == fqn
        }

        private fun productText(actual: KtExpression?, expected: KtExpression?): KtExpression? {
            val output = actual as? KtDotQualifiedExpression ?: return null
            val literal = expected as? KtStringTemplateExpression ?: return null
            val text = (literal.entries.singleOrNull() as? KtLiteralStringTemplateEntry)?.text ?: return null
            val file = output.containingKtFile
            // Only direct constructors or explicitly typed parameters in the immediate function body.
            val receiver = output.receiverExpression
            val type = when (receiver) {
                is KtCallExpression -> receiver.calleeExpression?.text
                is KtDotQualifiedExpression -> {
                    val constructor = receiver.selectorExpression as? KtCallExpression ?: return null
                    "${receiver.receiverExpression.text}.${constructor.calleeExpression?.text}"
                }
                is KtNameReferenceExpression -> {
                    val block = generateSequence(output.parent) { it.parent }.filterIsInstance<KtBlockExpression>()
                        .firstOrNull() ?: return null
                    val function = block.parent as? KtNamedFunction ?: return null
                    if (block.statements.filterIsInstance<KtNamedDeclaration>().any { it.name == receiver.text }) return null
                    function.valueParameters.singleOrNull { it.name == receiver.text }?.typeReference?.text
                }
                else -> null
            }
            val selector = output.selectorExpression ?: return null
            val method = selector as? KtCallExpression
            val matches = when (type) {
                "CompactionPoint.Handoff" -> method?.calleeExpression?.text == "render" &&
                    file.exposes("$STABLE.CompactionPoint") && file.exposes("$STABLE.render") &&
                    listOf("Preceding items", "History through", "--agent ", "Never replay").any { it in text }
                "StableScriptRunExitedEvent" -> selector.text == "notice" && file.exposes("$STABLE.$type") &&
                    listOf("exited with code", "was killed", "disconnected (exit code unknown)").any { it in text }
                "AgentSummary" -> method?.calleeExpression?.text == "statusTokens" && method.valueArguments.isEmpty() &&
                    file.exposes("$CATALOG.AgentSummary") && file.exposes("$CATALOG.statusTokens") &&
                    text in setOf("Archived", "Scheduled", "Awaiting reply", "Running", "Awaiting event", "Error")
                "BusinessCallException" -> selector.text == "message" && file.exposes("$HTTP.$type") &&
                    listOf("Request not sent", "Request outcome unconfirmed", "Transient failure").any { text.startsWith(it) }
                else -> false
            }
            return output.takeIf { matches }
        }

        private val FORBIDDEN_PACKAGE_PREFIXES = listOf(
            "org.eclipse.jetty.",
            "kotlinx.browser.",
            "org.w3c.dom.",
            "com.jakewharton.mosaic.testing.",
        )

        private val FORBIDDEN_QUALIFIED_SYMBOLS = listOf(
            "io.ktor.server.engine.embeddedServer",
            "io.ktor.server.testing.testApplication",
            "java.net.ServerSocket",
        )

        private val FORBIDDEN_IDENTIFIERS = setOf(
            "KODEX_TEST_PG_DATABASE",
            "PostgresDatabase",
            "PostgreSQLContainer",
            "KODEX_TEST_REDIS",
            "ComposeViewport",
            "runComposeUiTest",
        )

        private val FORBIDDEN_STRING_TOKENS = listOf(
            "KODEX_TEST_PG_DATABASE",
            "KODEX_TEST_REDIS",
        ) + FORBIDDEN_QUALIFIED_SYMBOLS + FORBIDDEN_PACKAGE_PREFIXES

        internal fun normalizePath(raw: String): String {
            var path = raw.trim().replace('\\', '/')
            while ("//" in path) path = path.replace("//", "/")
            while (path.startsWith("./")) path = path.removePrefix("./")
            return path
        }

        internal fun normalizePrefix(raw: String): String? {
            var prefix = raw.trim().replace('\\', '/')
            while ("//" in prefix) prefix = prefix.replace("//", "/")
            while (prefix.startsWith("./")) prefix = prefix.removePrefix("./")
            prefix = prefix.trim('/')
            return prefix.takeIf { it.isNotEmpty() }
        }

        internal fun findMatchingForbiddenPrefix(normalizedPath: String, normalizedPrefixes: List<String>): String? {
            if (normalizedPrefixes.isEmpty()) return null
            var searchFrom = 0
            while (true) {
                val srcIndex = normalizedPath.indexOf("/src/", searchFrom)
                if (srcIndex < 0) return null
                val modulePart = normalizedPath.substring(0, srcIndex)
                val afterSrc = normalizedPath.substring(srcIndex + "/src/".length)
                val sourceSetDir = afterSrc.substringBefore('/', missingDelimiterValue = "")
                if (isTestSourceSetDir(sourceSetDir)) {
                    val matched = normalizedPrefixes.firstOrNull { prefix ->
                        modulePart == prefix || modulePart.endsWith("/$prefix")
                    }
                    if (matched != null) return "$matched/"
                }
                searchFrom = srcIndex + 1
            }
        }

        private fun isTestSourceSetDir(dir: String): Boolean =
            dir == "test" || (dir.length > 4 && dir.endsWith("Test"))

        private fun matchImport(fqName: String, isAllUnder: Boolean): String? {
            for (prefix in FORBIDDEN_PACKAGE_PREFIXES) {
                val pkg = prefix.removeSuffix(".")
                if (fqName.startsWith(prefix) || (isAllUnder && fqName == pkg)) return prefix
            }
            for (symbol in FORBIDDEN_QUALIFIED_SYMBOLS) {
                if (fqName == symbol || fqName.startsWith("$symbol.")) return symbol
            }
            if (!isAllUnder) {
                val segments = fqName.split('.')
                for (segment in segments) {
                    val matched = matchIdentifierToken(segment)
                    if (matched != null) return matched
                }
            }
            return null
        }

        private fun matchQualifiedReference(chain: String): String? {
            for (prefix in FORBIDDEN_PACKAGE_PREFIXES) {
                if (chain.startsWith(prefix)) return prefix
            }
            for (symbol in FORBIDDEN_QUALIFIED_SYMBOLS) {
                if (chain == symbol || chain.startsWith("$symbol.")) return symbol
            }
            for (segment in chain.split('.')) {
                val matched = matchIdentifierToken(segment)
                if (matched != null) return matched
            }
            return null
        }

        private fun matchUnqualifiedIdentifier(name: String, starImportedPackages: Set<String>): String? {
            matchIdentifierToken(name)?.let { return it }
            for (pkg in starImportedPackages) {
                val candidate = "$pkg.$name"
                if (candidate in FORBIDDEN_QUALIFIED_SYMBOLS) return candidate
            }
            return null
        }

        private fun matchIdentifierToken(name: String): String? = when {
            name in FORBIDDEN_IDENTIFIERS -> name
            name.startsWith("KODEX_TEST_REDIS") -> "KODEX_TEST_REDIS"
            else -> null
        }

        private fun extractRootQualifiedNameChain(expression: KtDotQualifiedExpression): String? {
            val parent = expression.parent
            if (parent is KtDotQualifiedExpression &&
                parent.receiverExpression === expression &&
                expression.selectorExpression is KtNameReferenceExpression
            ) {
                return null
            }
            val receiverChain = extractPlainNameChain(expression.receiverExpression) ?: return null
            val tail = selectorName(expression.selectorExpression) ?: return null
            return "$receiverChain.$tail"
        }

        private fun extractPlainNameChain(expression: KtExpression): String? = when (expression) {
            is KtNameReferenceExpression -> expression.getReferencedName()
            is KtDotQualifiedExpression -> {
                val selector = expression.selectorExpression as? KtNameReferenceExpression ?: return null
                val receiver = extractPlainNameChain(expression.receiverExpression) ?: return null
                "$receiver.${selector.getReferencedName()}"
            }
            else -> null
        }

        private fun selectorName(selector: KtExpression?): String? = when (selector) {
            is KtNameReferenceExpression -> selector.getReferencedName()
            is KtCallExpression -> (selector.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
            else -> null
        }

        private fun extractUserTypeChain(type: KtUserType): String? {
            val name = type.referencedName ?: return null
            val qualifier = type.qualifier ?: return name
            val qualifierChain = extractUserTypeChain(qualifier) ?: return null
            return "$qualifierChain.$name"
        }

        private fun isPartOfCheckedQualifiedChainOrType(expression: KtSimpleNameExpression): Boolean {
            if (expression.parent is KtUserType) return true
            val parent = expression.parent
            if (parent is KtCallExpression && parent.calleeExpression === expression) {
                val grandParent = parent.parent
                return grandParent is KtDotQualifiedExpression &&
                    grandParent.selectorExpression === parent &&
                    extractPlainNameChain(grandParent.receiverExpression) != null
            }
            if (parent is KtDotQualifiedExpression) {
                return if (parent.selectorExpression === expression) {
                    extractPlainNameChain(parent.receiverExpression) != null
                } else {
                    parent.receiverExpression === expression && selectorName(parent.selectorExpression) != null
                }
            }
            return false
        }
    }
}
