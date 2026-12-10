package io.github.stream29.kodex.lint

import dev.detekt.api.Config
import dev.detekt.test.lint
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CrossModuleImplImportTest {
    @Test
    fun `reports imported symbols and exact source lines including aliases and stars`() {
        val rule = CrossModuleImplImport(Config.empty)
        val findings = rule.lint(
            """
                package sample.feature.impl

                import library.service.impl.Worker as ExternalWorker
                import sample.feature.impl.Unowned
                import library.service.impl.*
                import library.service.contract.Worker
                import library.service.impldetail.Adapter
            """.trimIndent(),
        )
        assertEquals(
            listOf(
                Triple("CrossModuleImplImport", "library.service.impl.Worker", 3),
                Triple("CrossModuleImplImport", "sample.feature.impl.Unowned", 4),
                Triple("CrossModuleImplImport", "library.service.impl.*", 5),
            ),
            findings.map { Triple(rule.ruleName.value, it.entity.signature, it.entity.location.source.line) },
        )
    }
}
