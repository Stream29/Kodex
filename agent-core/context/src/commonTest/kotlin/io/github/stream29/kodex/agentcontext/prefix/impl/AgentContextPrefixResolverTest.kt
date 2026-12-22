package io.github.stream29.kodex.agentcontext.prefix.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.ProjectInstructionBudget
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.ProjectInstructionMaxBytes
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.consumeProjectInstruction
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.utils.testmodeldsl.propertySuite
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.io.files.Path
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

val agentContextPrefixResolverTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    propertySuite(
        name = "project UTF-8 budget with independent global instructions",
        edgeCases = buildMap {
            for (width in 1..4) for (delta in -1..1) {
                put("B${if (delta >= 0) "+" else ""}$delta, $width-byte final glyph", BudgetCase(width, delta, width.toLong()))
            }
            put("exact budget with trailing blank doc stays untruncated", BudgetCase(1, 0, 10L, addTrailingBlankDocument = true))
            put("exact budget with trailing non-blank doc truncates", BudgetCase(1, 0, 11L, addTrailingDocument = true))
            put("exact budget with upstream scan truncated propagates", BudgetCase(1, 0, 12L, scanTruncated = true))
            put("four-byte glyph does not fit in one remaining byte", BudgetCase(4, 3, 18L, addTrailingDocument = true))
            put("four-byte glyph does not fit in two remaining bytes", BudgetCase(4, 2, 19L))
            put("blank prefix before cutoff still truncates without emitting empty doc", BudgetCase(1, 1, 20L, blankPrefixBoundary = true))
            put("non-blank doc preserves surrounding whitespace without pre-trim", BudgetCase(1, -2, 21L, preserveOuterWhitespace = true))
        },
        generate = { random ->
            val width = random.nextInt(1, 5)
            BudgetCase(
                finalWidth = width,
                delta = random.nextInt(-1, maxOf(2, width)),
                layoutSeed = random.nextLong(),
                addTrailingDocument = random.nextBoolean(),
                addTrailingBlankDocument = random.nextBoolean(),
                scanTruncated = random.nextBoolean(),
            )
        },
        shrink = { case ->
            sequence {
                if (case.scanTruncated) yield(case.copy(scanTruncated = false))
                if (case.addTrailingBlankDocument) yield(case.copy(addTrailingBlankDocument = false))
                if (case.addTrailingDocument) yield(case.copy(addTrailingDocument = false))
                if (case.blankPrefixBoundary) yield(case.copy(blankPrefixBoundary = false))
                if (case.preserveOuterWhitespace) yield(case.copy(preserveOuterWhitespace = false))
                if (case.layoutSeed != 0L) yield(case.copy(layoutSeed = 0L))
                if (case.delta !in -1..1) yield(case.copy(delta = 1))
            }
        },
    ) { case ->
        val documents = budgetDocuments(case)
        val result = resolveDocuments(documents.map { it.document }, scanTruncated = case.scanTruncated)
        val project = result.agentMd.projectInstructions
        val oracle = projectBudgetOracle(documents)
        assertTrue(project.sumOf { it.text.encodeToByteArray(throwOnInvalidSequence = true).size } <= ProjectBudget)
        assertInstructions(oracle.instructions, project)
        assertEquals(case.scanTruncated || oracle.truncated, result.contextScanTruncated)
        assertInstructions(
            documents.filter { it.document.scope == "user" && it.document.content.isNotBlank() }.map {
                AgentsMdInstruction(source = Path(it.document.path), text = it.document.content)
            },
            result.agentMd.globalInstructions,
        )

        // Algebraic check on the shared ProjectInstructionBudget state transition and idempotency.
        var budget = ProjectInstructionBudget()
        val acceptedFromShared = mutableListOf<String>()
        for (doc in documents) {
            if (doc.document.scope == "user") continue
            val step = budget.consumeProjectInstruction(doc.document.content)
            if (step.nextBudget.truncated) assertEquals(0, step.nextBudget.remainingBytes)
            step.acceptedContent?.let { acceptedFromShared += it }
            budget = step.nextBudget
        }
        assertEquals(oracle.instructions.map { it.text }, acceptedFromShared)
        assertEquals(oracle.truncated, budget.truncated)

        // Re-applying consumeProjectInstruction to already accepted contents is idempotent and untruncated.
        var replayBudget = ProjectInstructionBudget()
        val replayed = mutableListOf<String>()
        for (text in acceptedFromShared) {
            val step = replayBudget.consumeProjectInstruction(text)
            assertFalse(step.dropped)
            assertFalse(step.nextBudget.truncated)
            replayed += requireNotNull(step.acceptedContent)
            replayBudget = step.nextBudget
        }
        assertEquals(acceptedFromShared, replayed)
        assertFalse(replayBudget.truncated)
    }

    test("ProjectInstructionBudget enforces invariants and blank/whitespace boundary rules") {
        assertEquals(ProjectBudget, ProjectInstructionMaxBytes)
        assertFailsWith<IllegalArgumentException> { ProjectInstructionBudget(remainingBytes = -1) }
        assertFailsWith<IllegalArgumentException> { ProjectInstructionBudget(remainingBytes = ProjectInstructionMaxBytes + 1) }
        assertFailsWith<IllegalArgumentException> { ProjectInstructionBudget(remainingBytes = 1, truncated = true) }

        val padded = "  keep padding  \n"
        val paddedStep = ProjectInstructionBudget().consumeProjectInstruction(padded)
        assertEquals(padded, paddedStep.acceptedContent)
        assertFalse(paddedStep.dropped)
        assertFalse(paddedStep.nextBudget.truncated)
        assertEquals(ProjectInstructionMaxBytes - padded.encodeToByteArray().size, paddedStep.nextBudget.remainingBytes)

        val exactZero = ProjectInstructionBudget(remainingBytes = 0, truncated = false)
        val blankAfterZero = exactZero.consumeProjectInstruction("   \n\t ")
        assertNull(blankAfterZero.acceptedContent)
        assertFalse(blankAfterZero.dropped)
        assertEquals(exactZero, blankAfterZero.nextBudget)

        val nonBlankAfterZero = exactZero.consumeProjectInstruction("x")
        assertNull(nonBlankAfterZero.acceptedContent)
        assertTrue(nonBlankAfterZero.dropped)
        assertEquals(ProjectInstructionBudget(remainingBytes = 0, truncated = true), nonBlankAfterZero.nextBudget)

        val blankPrefixCutoff = ProjectInstructionBudget(remainingBytes = 2).consumeProjectInstruction("  z")
        assertNull(blankPrefixCutoff.acceptedContent)
        assertTrue(blankPrefixCutoff.dropped)
        assertEquals(ProjectInstructionBudget(remainingBytes = 0, truncated = true), blankPrefixCutoff.nextBudget)
    }

    propertySuite(
        name = "repository skills win across scopes and last definition wins within each scope",
        edgeCases = mapOf(
            "later user cannot hide repository" to listOf(
                SkillDoc("tools", "project"), SkillDoc("tools", "project"), SkillDoc("tools", "user"),
                SkillDoc("user-only", "user"), SkillDoc("user-only", "user"),
            ),
        ),
        generate = { random ->
            (List(random.nextInt(2, 13)) {
                SkillDoc(listOf("tools", "search", "review").random(random), listOf("user", "project").random(random))
            } + listOf(
                SkillDoc("tools", "project"), SkillDoc("tools", "project"), SkillDoc("tools", "user"),
                SkillDoc("user-only", "user"), SkillDoc("user-only", "user"),
            )).shuffled(random)
        },
        shrink = { skills -> skills.indices.asSequence().map { skills.take(it) + skills.drop(it + 1) } },
    ) { skills ->
        val documents = skills.mapIndexed { index, skill ->
            RemoteContextDocument(
                "/root/$index/${skill.name}/SKILL.md", skill.scope, "skill",
                "---\nname: ${skill.name}\ndescription: definition $index\n---",
            )
        }
        val winners = skills.map { it.name }.distinct().associateWith { name ->
            val indices = skills.indices.filter { skills[it].name == name }
            indices.lastOrNull { skills[it].scope == "project" } ?: indices.last()
        }
        val resolved = resolveDocuments(documents).availableSkills
        assertEquals(winners.size, resolved.size)
        assertEquals(winners.mapValues { Path(documents[it.value].path) }, resolved.associate { it.name to it.path })
        assertEquals(winners.mapValues { "definition ${it.value}" }, resolved.associate { it.name to it.description })
    }
}

private const val ProjectBudget = 32 * 1024

private data class BudgetCase(
    val finalWidth: Int,
    val delta: Int,
    val layoutSeed: Long,
    val addTrailingDocument: Boolean = false,
    val addTrailingBlankDocument: Boolean = false,
    val scanTruncated: Boolean = false,
    val blankPrefixBoundary: Boolean = false,
    val preserveOuterWhitespace: Boolean = false,
)
private data class Glyph(val text: String, val bytes: Int)
private data class BudgetDocument(val document: RemoteContextDocument, val glyphs: List<Glyph>)
private data class BudgetOracleResult(val instructions: List<AgentsMdInstruction>, val truncated: Boolean)
private data class SkillDoc(val name: String, val scope: String)

private val glyphsByWidth = listOf(
    listOf(Glyph("x", 1), Glyph("Z", 1)),
    listOf(Glyph("é", 2), Glyph("¢", 2)),
    listOf(Glyph("界", 3), Glyph("€", 3)),
    listOf(Glyph("🦊", 4), Glyph("🙂", 4)),
)

private fun budgetDocuments(case: BudgetCase): List<BudgetDocument> = buildList {
    val random = Random(case.layoutSeed)
    fun glyphs(bytes: Int) = buildList {
        var remaining = bytes
        while (remaining > 0) {
            val width = random.nextInt(1, minOf(remaining, 4) + 1)
            add(glyphsByWidth[width - 1].random(random))
            remaining -= width
        }
    }
    fun addDocument(scope: String, text: List<Glyph>) {
        val kind = if (size % 2 == 0) "agents_md" else "agents_override_md"
        add(BudgetDocument(RemoteContextDocument("/root/$scope/$size/AGENTS.md", scope, kind, text.joinToString("") { it.text }), text))
    }

    addDocument("user", glyphs(ProjectBudget + random.nextInt(1, 17)))
    if (case.blankPrefixBoundary) {
        addDocument("project", glyphs(ProjectBudget - 2))
        addDocument("project", listOf(Glyph(" ", 1), Glyph(" ", 1), Glyph("x", 1)))
        addDocument("project", listOf(Glyph("y", 1)))
    } else if (case.preserveOuterWhitespace) {
        addDocument("project", listOf(Glyph(" ", 1), Glyph("x", 1), Glyph(" ", 1), Glyph("\n", 1)))
    } else {
        var remaining = ProjectBudget + case.delta - case.finalWidth
        repeat(random.nextInt(2, 6)) {
            val bytes = random.nextInt(1, remaining / 2)
            addDocument("project", glyphs(bytes))
            remaining -= bytes
        }
        addDocument("user", glyphs(random.nextInt(4, 40)))
        addDocument("project", glyphs(remaining) + glyphsByWidth[case.finalWidth - 1].random(random))
    }
    if (case.addTrailingBlankDocument) addDocument("project", listOf(Glyph(" ", 1), Glyph("\n", 1), Glyph("\t", 1)))
    if (case.addTrailingDocument) addDocument("project", listOf(Glyph("a", 1)))
    addDocument("user", glyphs(19))
}

// Walk known whole glyphs, not UTF-8 continuation bytes. Stop at the first glyph that does not fit.
private fun projectBudgetOracle(documents: List<BudgetDocument>): BudgetOracleResult {
    var bytes = 0
    var truncated = false
    val instructions = buildList {
        for ((document, glyphs) in documents) {
            if (document.scope == "user") continue
            if (document.content.isBlank()) continue
            if (truncated) continue
            val accepted = glyphs.takeWhile { glyph ->
                if (bytes + glyph.bytes <= ProjectBudget) {
                    bytes += glyph.bytes
                    true
                } else {
                    false
                }
            }
            val text = accepted.joinToString("") { it.text }
            if (text.isNotBlank()) {
                add(AgentsMdInstruction(source = Path(document.path), text = text))
            }
            if (accepted.size != glyphs.size) {
                truncated = true
            }
        }
    }
    return BudgetOracleResult(instructions, truncated)
}

private fun assertInstructions(expected: List<AgentsMdInstruction>, actual: List<AgentsMdInstruction>) {
    assertEquals(expected.map { it.source }, actual.map { it.source })
    for ((expectedDoc, actualDoc) in expected.zip(actual)) {
        if (expectedDoc.text == actualDoc.text) continue
        val shared = minOf(expectedDoc.text.length, actualDoc.text.length)
        val firstDifference = (0 until shared).firstOrNull { expectedDoc.text[it] != actualDoc.text[it] } ?: shared
        throw AssertionError(
            "${expectedDoc.source}: first difference at UTF-16 offset $firstDifference; " +
                "expected ${expectedDoc.text.length} code units, got ${actualDoc.text.length}",
        )
    }
}

private suspend fun resolveDocuments(
    documents: List<RemoteContextDocument>,
    scanTruncated: Boolean = false,
) =
    AgentContextPrefixResolver(
        MutableStateFlow(TestContext()),
        { _, _, _ -> RemoteContextScan.Available(documents, truncated = scanTruncated) },
    ).resolve(settings("/root/project"), AgentId(8))

private data class TestContext(
    override val sources: AgentContextSourceSettings = AgentContextSourceSettings(),
) : AgentContextSettings
private fun settings(path: String = ".") = KodexAgentSettings(
    cwd = AgentCwd("test-env", path),
    runner = AgentRunnerSettings.fresh(AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("model"))),
)
