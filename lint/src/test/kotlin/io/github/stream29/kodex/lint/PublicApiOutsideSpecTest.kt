package io.github.stream29.kodex.lint

import dev.detekt.api.Config
import dev.detekt.test.lint
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import org.jetbrains.kotlin.psi.KtNamedDeclaration

class PublicApiOutsideSpecTest {
    @TestFactory
    fun declarations() = listOf(
        Case("public function", "public fun run() = Unit", "run"),
        Case("implicit public function", "fun run() = Unit", "run"),
        Case("public extension", "public fun String.run() = length", "run"),
        Case("suspend function", "public suspend fun run() = Unit", "run"),
        Case("inline function", "public inline fun run() = Unit", "run"),
        Case("public property", "public val value = 1", "value"),
        Case("implicit public property", "var value = 1", "value"),
        Case("public class", "public class Service { fun run() {} }", "Service"),
        Case("public interface", "public interface Service { fun run() }", "Service"),
        Case("public object", "public object Service { fun run() {} }", "Service"),
        Case("public typealias", "public typealias Name = String", "Name"),
        Case("public expect outside spec", "public expect fun run(): Unit", "run"),
        Case("internal function", "internal fun run() = Unit"),
        Case("private function", "private fun run() = Unit"),
        Case("internal property", "internal val value = 1"),
        Case("private property", "private val value = 1"),
        Case("internal typealias", "internal typealias Name = String"),
        Case("internal class override", "internal class Impl : Runnable { override fun run() {} }"),
        Case("private class public member", "private class Impl { public fun run() {} }"),
        Case("internal interface", "internal interface Service { fun run() }"),
        Case("internal nested tree", "internal object Host { public class Nested { fun run() {} } }"),
        Case("actual function", "public actual fun run() = Unit"),
        Case("actual property", "public actual val value = 1"),
        Case("actual typealias", "public actual typealias Name = String"),
        Case("actual class member", "public actual class Impl { public actual fun run() {} }"),
        Case("actual override", "actual class Impl : Port { actual override fun run() {} }"),
        Case("unmarked actual-class override", "actual class Impl : Port { override fun run() {} }", "run"),
        Case("actual class extra member", "public actual class Impl { public fun extra() {} }", "extra"),
        Case("actual class implicit member", "public actual class Impl { fun extra() {} }", "extra"),
        Case("actual class internal member", "public actual class Impl { internal fun extra() {} }"),
        Case("actual nested class", "public actual class Host { public actual class Child }"),
        Case("extra nested class", "public actual class Host { public class Child }", "Child"),
        Case("actual companion", "public actual class Host { public actual companion object }"),
        Case("extra companion", "public actual class Host { public companion object }", "Companion"),
        Case("actual primary constructor", "actual class Host actual constructor(value: Int)"),
        Case("ordinary constructor", "actual class Host constructor(value: Int)", "Host"),
        Case("actual constructor property", "actual class Host actual constructor(actual val value: Int)"),
        Case("extra constructor property", "actual class Host actual constructor(val value: Int)", "value"),
        Case("internal constructor property", "actual class Host actual constructor(internal val value: Int)"),
        Case("private constructor", "actual class Host private constructor(value: Int)"),
        Case("private constructor public property", "actual class Host private constructor(val value: Int)", "value"),
        Case("actual secondary constructor", "actual class Host { actual constructor(value: Int) }"),
        Case("extra secondary constructor", "actual class Host { constructor(value: Int) }", "Host"),
        Case("function locals", "actual fun run() { class Local; fun local() {} }"),
        Case("property expression", "actual val service = object : Runnable { override fun run() {} }"),
        Case("initializer implementation", "actual class Host { init { use(object : Port { override fun run() {} }) } }"),
        Case("object delegation", "actual class Host : Port by object : Port { override fun run() {} }"),
        Case("initializer locals", "actual class Host { init { class Local; fun local() {} } }"),
        Case("actual property getter body", "actual val value: Int get() { class Local; return 1 }"),
        Case("actual enum structure", "actual enum class Mode { One, Two; actual fun run() {} }"),
        Case("actual enum extra method", "actual enum class Mode { One; fun extra() {} }", "extra"),
        Case("protected export", "actual open class Host { protected fun extra() {} }", "extra"),
        Case("two top-level violations", "fun one() {}\n\nfun two() {}", listOf("one" to 1, "two" to 3)),
    ).map { case ->
        dynamicTest(case.name) {
            val rule = PublicApiOutsideSpec(Config.empty)
            val ordering = compareBy<Pair<String, Int>> { it.first }.thenBy { it.second }
            val findings = rule.lint(case.code).map {
                val symbol = (it.entity.ktElement as KtNamedDeclaration).name ?: "<constructor>"
                symbol to it.entity.location.source.line
            }.sortedWith(ordering)
            assertEquals(case.findings.sortedWith(ordering), findings, case.code)
        }
    }

    private data class Case(val name: String, val code: String, val findings: List<Pair<String, Int>> = emptyList()) {
        constructor(name: String, code: String, symbol: String) : this(name, code, listOf(symbol to 1))
    }
}
