package io.github.stream29.kodex.agentcontext.prefix.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.MaxContextDocuments
import io.github.stream29.kodex.agentcontext.contract.MaxEncodedContextDocumentsBytes
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.contract.mergeContextDocuments
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.AgentsMdInstruction
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.ProjectInstructionBudget
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.ProjectInstructionMaxBytes
import io.github.stream29.kodex.agentcontext.prefix.agentsmd.contract.consumeProjectInstruction
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.AvailableSkill
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillScope
import io.github.stream29.kodex.agentcontext.prefix.skill.contract.SkillSource
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.utils.testmodeldsl.propertySuite
import kotlinx.io.files.Path
import kotlinx.serialization.builtins.ListSerializer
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
            put("exact budget without trailing documents", BudgetCase(1, 0, 12L))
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
            )
        },
        shrink = { case ->
            sequence {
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
        val result = resolveDocuments(documents.map { it.document })
        val global = documents.filter { it.document.scope == "user" && it.document.content.isNotBlank() }.map {
            AgentsMdInstruction(source = Path(it.document.path), text = it.document.content)
        }
        val oracle = projectBudgetOracle(documents)
        assertInstructions(global + oracle.instructions, result.agentMd)
        val project = result.agentMd.drop(global.size)
        assertTrue(project.sumOf { it.text.encodeToByteArray(throwOnInvalidSequence = true).size } <= ProjectBudget)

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

    test("context source models enforce customRootIndex invariants") {
        assertFailsWith<IllegalArgumentException> {
            RemoteContextDocument("/a/AGENTS.md", "user", "agents_md", "x", customRootIndex = -1)
        }
        assertFailsWith<IllegalArgumentException> {
            RemoteContextDocument("/a/AGENTS.md", "project", "agents_md", "x", customRootIndex = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            AgentsMdInstruction(Path("/a/AGENTS.md"), "x", customRootIndex = -1)
        }
        assertFailsWith<IllegalArgumentException> {
            AvailableSkill(
                name = "s",
                description = "d",
                path = Path("/a/skills/s/SKILL.md"),
                source = SkillSource("env-a", SkillScope.User, Path("/a")),
                customRootIndex = -1,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            AvailableSkill(
                name = "s",
                description = "d",
                path = Path("/a/skills/s/SKILL.md"),
                source = SkillSource("env-a", SkillScope.Repo, Path("/a")),
                customRootIndex = 0,
            )
        }
    }

    test("mergeContextDocuments orders groups canonically and preserves non-custom order") {
        val builtInInst1 = RemoteContextDocument("/home/z/AGENTS.md", "user", "agents_md", "u1", "env-h", "host")
        val builtInInst2 = RemoteContextDocument("/home/a/AGENTS.md", "user", "agents_override_md", "u2", "env-h", "host")
        val customInst0 = RemoteContextDocument("/z/AGENTS.md", "user", "agents_md", "c0", "env-a", "A", customRootIndex = 0)
        val customInst1 = RemoteContextDocument("/m/AGENTS.md", "user", "agents_md", "c1", "env-b", "B", customRootIndex = 1)
        val customInst2 = RemoteContextDocument("/a/AGENTS.md", "user", "agents_md", "c2", "env-a", "A", customRootIndex = 2)
        val projectInst1 = RemoteContextDocument("/repo/z/AGENTS.md", "project", "agents_md", "p1", "env-h", "host")
        val projectInst2 = RemoteContextDocument("/repo/a/AGENTS.md", "project", "agents_override_md", "p2", "env-h", "host")
        val builtInSkill1 = RemoteContextDocument("/home/z/skills/s/SKILL.md", "user", "skill", "bs1", "env-h", "host")
        val builtInSkill2 = RemoteContextDocument("/home/a/skills/s/SKILL.md", "user", "skill", "bs2", "env-h", "host")
        val customSkill0 = RemoteContextDocument("/z/skills/s/SKILL.md", "user", "skill", "cs0", "env-a", "A", customRootIndex = 0)
        val customSkill1a = RemoteContextDocument("/m/skills/a/SKILL.md", "user", "skill", "cs1a", "env-b", "B", customRootIndex = 1)
        val customSkill1z = RemoteContextDocument("/m/skills/z/SKILL.md", "user", "skill", "cs1z", "env-b", "B", customRootIndex = 1)
        val customSkill2 = RemoteContextDocument("/a/skills/s/SKILL.md", "user", "skill", "cs2", "env-a", "A", customRootIndex = 2)
        val projectSkill1 = RemoteContextDocument("/repo/z/skills/s/SKILL.md", "project", "skill", "ps1", "env-h", "host")
        val projectSkill2 = RemoteContextDocument("/repo/a/skills/s/SKILL.md", "project", "skill", "ps2", "env-h", "host")

        val current = listOf(
            projectSkill1, builtInSkill1, customSkill2, customSkill1z, projectInst1, customInst2, builtInInst1, customInst0,
        )
        val incoming = listOf(
            projectSkill2, builtInSkill2, customSkill0, customSkill1a, projectInst2, builtInInst2, customInst1,
        )
        val expected = listOf(
            builtInInst1, builtInInst2,
            customInst0, customInst1, customInst2,
            projectInst1, projectInst2,
            builtInSkill1, builtInSkill2,
            customSkill0, customSkill1a, customSkill1z, customSkill2,
            projectSkill1, projectSkill2,
        )
        assertEquals(expected, mergeContextDocuments(current, incoming))
    }

    test("mergeContextDocuments enforces file count and encoded byte prefix bounds") {
        val many = List(MaxContextDocuments + 10) { index ->
            RemoteContextDocument(
                path = "/u/$index/skills/s/SKILL.md",
                scope = "user",
                kind = "skill",
                content = "d$index",
            )
        }
        val singleBatchCountTrimmed = mergeContextDocuments(emptyList(), many)
        assertEquals(MaxContextDocuments, singleBatchCountTrimmed.size)
        assertEquals(many.take(MaxContextDocuments), singleBatchCountTrimmed)

        val priorityInstruction = RemoteContextDocument("/u/AGENTS.md", "user", "agents_md", "keep")
        val displacedTail = mergeContextDocuments(many.take(MaxContextDocuments), listOf(priorityInstruction))
        assertEquals(MaxContextDocuments, displacedTail.size)
        assertEquals(priorityInstruction, displacedTail.first())
        assertEquals(many.take(MaxContextDocuments - 1), displacedTail.drop(1))

        val chunk = "a".repeat(240 * 1024)
        val nineInstructions = List(9) { index ->
            RemoteContextDocument(
                path = "/c/$index/AGENTS.md",
                scope = "user",
                kind = "agents_md",
                content = chunk,
                environmentId = "env-a",
                environmentName = "alpha",
                customRootIndex = index,
            )
        }
        val trailingSmallSkill = RemoteContextDocument(
            path = "/c/99/skills/s/SKILL.md",
            scope = "user",
            kind = "skill",
            content = "x",
            environmentId = "env-b",
            environmentName = "beta",
            customRootIndex = 99,
        )
        val firstEight = nineInstructions.take(8)
        val mergedEight = mergeContextDocuments(emptyList(), nineInstructions + trailingSmallSkill)
        assertEquals(firstEight, mergedEight)
        assertTrue(encodedContextListBytes(mergedEight) <= MaxEncodedContextDocumentsBytes)

        val probe = RemoteContextDocument(
            path = "/c/8/AGENTS.md",
            scope = "user",
            kind = "agents_md",
            content = "",
            environmentId = "env-a",
            environmentName = "alpha",
            customRootIndex = 8,
        )
        val emptyProbeBytes = EnvironmentControlJson.encodeToString(RemoteContextDocument.serializer(), probe).encodeToByteArray().size
        val fillerSize = MaxEncodedContextDocumentsBytes - encodedContextListBytes(firstEight) - 1 - emptyProbeBytes
        assertTrue(fillerSize > 0)
        val exactFit = probe.copy(content = "a".repeat(fillerSize))
        val oneByteOver = probe.copy(content = "a".repeat(fillerSize + 1))

        val exactMerged = mergeContextDocuments(firstEight, listOf(exactFit, trailingSmallSkill))
        assertEquals(firstEight + exactFit, exactMerged)
        assertEquals(MaxEncodedContextDocumentsBytes, encodedContextListBytes(exactMerged))

        val overMerged = mergeContextDocuments(firstEight, listOf(oneByteOver, trailingSmallSkill))
        assertEquals(firstEight, overMerged)
        assertTrue(encodedContextListBytes(overMerged) <= MaxEncodedContextDocumentsBytes)

        val folded = (listOf(firstEight.take(3), firstEight.drop(3), listOf(oneByteOver, trailingSmallSkill)))
            .fold(emptyList<RemoteContextDocument>(), ::mergeContextDocuments)
        assertEquals(overMerged, folded)
    }

    test("resolver preserves structured origins and picks A:/a over B:/m and A:/z") {
        val docs = listOf(
            RemoteContextDocument(
                path = "/a/skills/shared/SKILL.md",
                scope = "user",
                kind = "skill",
                content = "---\nname: shared\ndescription: from A:/a\n---",
                environmentId = "env-a",
                environmentName = "alpha",
                customRootIndex = 2,
            ),
            RemoteContextDocument(
                path = "/z/skills/shared/SKILL.md",
                scope = "user",
                kind = "skill",
                content = "---\nname: shared\ndescription: from A:/z\n---",
                environmentId = "env-a",
                environmentName = "alpha",
                customRootIndex = 0,
            ),
            RemoteContextDocument(
                path = "/m/skills/shared/SKILL.md",
                scope = "user",
                kind = "skill",
                content = "---\nname: shared\ndescription: from B:/m\n---",
                environmentId = "env-b",
                environmentName = null,
                customRootIndex = 1,
            ),
            RemoteContextDocument(
                path = "/m/z/skills/same-root/SKILL.md",
                scope = "user",
                kind = "skill",
                content = "---\nname: same-root\ndescription: from B:/m/z\n---",
                environmentId = "env-b",
                environmentName = null,
                customRootIndex = 1,
            ),
            RemoteContextDocument(
                path = "/m/a/skills/same-root/SKILL.md",
                scope = "user",
                kind = "skill",
                content = "---\nname: same-root\ndescription: from B:/m/a\n---",
                environmentId = "env-b",
                environmentName = null,
                customRootIndex = 1,
            ),
            RemoteContextDocument(
                path = "/repo/skills/repo-wins/SKILL.md",
                scope = "project",
                kind = "skill",
                content = "---\nname: repo-wins\ndescription: from repo\n---",
                environmentId = "env-h",
                environmentName = "host",
                customRootIndex = null,
            ),
            RemoteContextDocument(
                path = "/a/skills/repo-wins/SKILL.md",
                scope = "user",
                kind = "skill",
                content = "---\nname: repo-wins\ndescription: from A:/a\n---",
                environmentId = "env-a",
                environmentName = "alpha",
                customRootIndex = 2,
            ),
            RemoteContextDocument(
                path = "/m/AGENTS.md",
                scope = "user",
                kind = "agents_md",
                content = "from B",
                environmentId = "env-b",
                environmentName = null,
                customRootIndex = 1,
            ),
            RemoteContextDocument(
                path = "/home/AGENTS.md",
                scope = "user",
                kind = "agents_md",
                content = "from home",
                environmentId = "env-h",
                environmentName = "host",
                customRootIndex = null,
            ),
            RemoteContextDocument(
                path = "/repo/AGENTS.md",
                scope = "project",
                kind = "agents_md",
                content = "from repo",
                environmentId = "env-h",
                environmentName = "host",
                customRootIndex = null,
            ),
        )
        val prefix = resolveDocuments(docs)
        assertEquals(
            listOf(
                AgentsMdInstruction(Path("/home/AGENTS.md"), "from home", "env-h", "host", null),
                AgentsMdInstruction(Path("/m/AGENTS.md"), "from B", "env-b", null, 1),
                AgentsMdInstruction(Path("/repo/AGENTS.md"), "from repo", "env-h", "host", null),
            ),
            prefix.agentMd,
        )
        assertEquals(3, prefix.availableSkills.size)
        val byName = prefix.availableSkills.associateBy { it.name }
        val shared = byName.getValue("shared")
        assertEquals("from A:/a", shared.description)
        assertEquals(Path("/a/skills/shared/SKILL.md"), shared.path)
        assertEquals("env-a", shared.source.authorityId)
        assertEquals("env-a", shared.environmentId)
        assertEquals("alpha", shared.environmentName)
        assertEquals(2, shared.customRootIndex)

        val sameRoot = byName.getValue("same-root")
        assertEquals("from B:/m/z", sameRoot.description)
        assertEquals(Path("/m/z/skills/same-root/SKILL.md"), sameRoot.path)
        assertEquals("env-b", sameRoot.source.authorityId)
        assertEquals("env-b", sameRoot.environmentId)
        assertNull(sameRoot.environmentName)
        assertEquals(1, sameRoot.customRootIndex)

        val repoWins = byName.getValue("repo-wins")
        assertEquals("from repo", repoWins.description)
        assertEquals(SkillScope.Repo, repoWins.source.scope)
        assertEquals(Path("/repo/skills/repo-wins/SKILL.md"), repoWins.path)
        assertEquals("env-h", repoWins.source.authorityId)
        assertEquals("env-h", repoWins.environmentId)
        assertEquals("host", repoWins.environmentName)
        assertNull(repoWins.customRootIndex)
    }
}

private fun encodedContextListBytes(documents: List<RemoteContextDocument>): Int =
    EnvironmentControlJson.encodeToString(
        ListSerializer(RemoteContextDocument.serializer()),
        documents,
    ).encodeToByteArray().size

private const val ProjectBudget = 32 * 1024

private data class BudgetCase(
    val finalWidth: Int,
    val delta: Int,
    val layoutSeed: Long,
    val addTrailingDocument: Boolean = false,
    val addTrailingBlankDocument: Boolean = false,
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

private suspend fun resolveDocuments(documents: List<RemoteContextDocument>) =
    AgentContextPrefixResolver(
        AgentContextSourceSettings(),
        cwdEnvironmentName = { "test" },
        agentPathProvider = { emptyList() },
        remoteContextProvider = { _, _, _ -> documents },
    ).resolve(settings("/root/project"), AgentId(8))

private fun settings(path: String = ".") = KodexAgentSettings(
    cwd = AgentCwd("test-env", path),
    runner = AgentRunnerSettings.fresh(LlmConfig.Codex(providerId = "test-provider", model = OpenAiModelId("model"), effort = ReasoningEffort.Medium)),
)
