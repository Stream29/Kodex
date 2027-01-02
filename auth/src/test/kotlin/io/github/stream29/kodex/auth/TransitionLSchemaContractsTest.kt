package io.github.stream29.kodex.auth

import de.infix.testBalloon.framework.core.testSuite
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val CanonicalSwitchSqlFenceBody: String = """
DECLARE
    v_ver TEXT;
BEGIN
    IF session_user = 'kodex_maint' THEN
        IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
        RETURN NEW;
    END IF;
    v_ver := nullif(pg_catalog.current_setting('kodex.app_version', true), '');
    IF v_ver = ANY ('{0.23.9,0.23.10,0.23.11}'::text[]) THEN
        RAISE EXCEPTION 'Storage handoff required' USING ERRCODE = 'KD426';
    ELSIF v_ver = ANY ('{0.24.0}'::text[]) THEN
        IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
        RETURN NEW;
    ELSE
        RAISE EXCEPTION 'Unsupported or missing kodex.app_version' USING ERRCODE = '42501';
    END IF;
END;
""".trimIndent()

private val CanonicalAppCommitsViewDef: String = """
 SELECT c.id, c.agent_id, c.commit_index, c.part_index, c.commit_type, c.created_at,
        CASE
            WHEN (p.commit_id IS NULL) THEN c.payload
            WHEN ((p.agent_id = c.agent_id) AND (p.commit_index = c.commit_index) AND (p.part_index = c.part_index)
                  AND (p.commit_type = c.commit_type) AND (p.old_payload = c.payload)
                  AND (p.old_is_public = p.new_is_public)
                  AND (p.old_payload_sha256 = encode(sha256(convert_to((c.payload)::text, 'UTF8'::name)), 'hex'::text)))
            THEN p.new_payload
            ELSE public_v24_app.kodex_v24_patch_mismatch()
        END AS payload,
        c.source_event_id
   FROM ((public.agent_commits c
     LEFT JOIN public.kodex_v24_commit_patch p ON ((p.commit_id = c.id)))
     CROSS JOIN (SELECT 1) read_only);
""".trimIndent()

private val CanonicalRoCommitsViewDef: String = """
 SELECT v.id, v.agent_id, v.commit_index, v.part_index, v.commit_type, v.created_at, v.payload, v.source_event_id
   FROM (SELECT c.id, c.agent_id, c.commit_index, c.part_index, c.commit_type, c.created_at,
                CASE
                    WHEN (p.commit_id IS NULL) THEN c.payload
                    WHEN ((p.agent_id = c.agent_id) AND (p.commit_index = c.commit_index) AND (p.part_index = c.part_index)
                          AND (p.commit_type = c.commit_type) AND (p.old_payload = c.payload)
                          AND (p.old_is_public IS TRUE) AND (p.new_is_public IS TRUE)
                          AND (p.old_payload_sha256 = encode(sha256(convert_to((c.payload)::text, 'UTF8'::name)), 'hex'::text)))
                    THEN p.new_payload
                    ELSE public_v24_ro.kodex_v24_patch_mismatch()
                END AS payload,
                c.source_event_id
           FROM ((public.agent_commits c
             LEFT JOIN public.kodex_v24_commit_patch p ON ((p.commit_id = c.id)))
             CROSS JOIN (SELECT 1) read_only)
          WHERE public.is_public_agent_commit(c.commit_type, c.payload)) v
  WHERE public.is_public_agent_commit(v.commit_type, v.payload);
""".trimIndent()

private val CanonicalAppPreviewViewDef: String = """
 SELECT agent_commits.agent_id, agent_commits.commit_index, agent_commits.part_index,
        agent_commits.commit_type, agent_commits.created_at,
        octet_length((agent_commits.payload)::text) AS payload_bytes,
        "left"(regexp_replace((agent_commits.payload)::text, 'data:image/[^;"''[:space:]]+;base64,[A-Za-z0-9+/=]+'::text, '[data:image redacted]'::text, 'gi'::text), 1200) AS preview
   FROM (public_v24_app.agent_commits
     CROSS JOIN ( SELECT 1) read_only)
  WHERE public.is_public_agent_commit(agent_commits.commit_type, agent_commits.payload);
""".trimIndent()

private val CanonicalRoPreviewViewDef: String = """
 SELECT agent_commits.agent_id, agent_commits.commit_index, agent_commits.part_index,
        agent_commits.commit_type, agent_commits.created_at,
        octet_length((agent_commits.payload)::text) AS payload_bytes,
        "left"(regexp_replace((agent_commits.payload)::text, 'data:image/[^;"''[:space:]]+;base64,[A-Za-z0-9+/=]+'::text, '[data:image redacted]'::text, 'gi'::text), 1200) AS preview
   FROM (public_v24_ro.agent_commits
     CROSS JOIN (SELECT 1) read_only)
  WHERE public.is_public_agent_commit(agent_commits.commit_type, agent_commits.payload);
""".trimIndent()

private fun locateKodexRootOrNull(): Path? {
    var cursor: Path? = Path.of("").toAbsolutePath().normalize()
    while (cursor != null) {
        if (Files.isRegularFile(cursor.resolve("settings.gradle.kts")) &&
            Files.isDirectory(cursor.resolve("backend/persistence/src/main")) &&
            Files.isDirectory(cursor.resolve("agent-core/storage/postgres/src/main"))
        ) {
            return cursor
        }
        cursor = cursor.parent
    }
    return null
}

val transitionLSchemaContractsTest by testSuite {
    test("P2-04 row-shape CHECK contract enforces exact 4867-char strict IS TRUE definition and L0/L1 separation") {
        assertEquals(4867, TransitionLRowShapeCheckValidatedDef.length)
        assertTrue(TransitionLRowShapeCheckValidatedDef.contains("IS TRUE"))
        assertTrue(TransitionLRowShapeCheckValidatedDef.contains("'{artifact,type}'"))
        assertTrue(TransitionLRowShapeCheckValidatedDef.contains("'interactionId'"))
        assertTrue(TransitionLRowShapeCheckValidatedDef.contains("'{diagnostics,turn_state_adopted}'"))
        assertTrue(TransitionLRowShapeCheckValidatedDef.contains("'^[1-9][0-9]{0,9}$'"))

        assertEquals("L0", evaluateTransitionLRowShapeCheckDef(convalidated = false, deparsedConstraintDef = TransitionLRowShapeCheckNotValidDef))
        assertEquals("L1", evaluateTransitionLRowShapeCheckDef(convalidated = true, deparsedConstraintDef = TransitionLRowShapeCheckValidatedDef))

        // Validated flag mismatch or drifted/pre-P2-04 CHECK must fail closed.
        assertFailsWith<IllegalStateException> {
            evaluateTransitionLRowShapeCheckDef(convalidated = true, deparsedConstraintDef = TransitionLRowShapeCheckNotValidDef)
        }
        assertFailsWith<IllegalStateException> {
            evaluateTransitionLRowShapeCheckDef(convalidated = false, deparsedConstraintDef = TransitionLRowShapeCheckValidatedDef)
        }
        assertFailsWith<IllegalStateException> {
            evaluateTransitionLRowShapeCheckDef(convalidated = true, deparsedConstraintDef = TransitionLRowShapeCheckValidatedDef.replace("IS TRUE", ""))
        }
    }

    test("N1 static guard rejects illegal pg_catalog type aliases and special expressions across persistence SQL") {
        assertEquals(
            listOf("pg_catalog.bigint", "pg_catalog.integer", "pg_catalog.session_user", "pg_catalog.coalesce"),
            findIllegalPgCatalogQualifiers(
                "SELECT p.oid::pg_catalog.bigint, x::pg_catalog.integer, pg_catalog.session_user, pg_catalog.coalesce(a, 0)",
            ),
        )
        assertEquals(
            emptyList(),
            findIllegalPgCatalogQualifiers(
                "SELECT p.oid::pg_catalog.int8, c.oid::pg_catalog.oid, x::pg_catalog.int4, pg_catalog.current_schema(), pg_catalog.left(s, 2)",
            ),
        )

        val repoRoot = checkNotNull(locateKodexRootOrNull()) {
            "Expected to locate Kodex repository root from test working directory."
        }
        val scanDirs = listOf(
            repoRoot.resolve("backend/persistence/src/main"),
            repoRoot.resolve("agent-core/storage/postgres/src/main"),
        )
        val violations = mutableListOf<String>()
        for (dir in scanDirs) {
            Files.walk(dir).use { stream ->
                stream
                    .filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }
                    .forEach { file ->
                        val hits = findIllegalPgCatalogQualifiers(Files.readString(file, StandardCharsets.UTF_8))
                        if (hits.isNotEmpty()) {
                            violations += "${repoRoot.relativize(file)}: $hits"
                        }
                    }
            }
        }
        assertEquals(emptyList(), violations, "Persistence/storage Kotlin SQL must not contain illegal pg_catalog.* qualifiers.")
    }

    test("parseAndVerifyFenceFunctionBody enforces exact edge version closed sets and rejects extra unknown versions") {
        val facts = parseAndVerifyFenceFunctionBody(CanonicalSwitchSqlFenceBody, requiredAllowedVersion = "0.24.0")
        assertEquals("kodex_maint", facts.maintenanceUser)
        assertEquals(setOf("0.23.9", "0.23.10", "0.23.11"), facts.oldVersions)
        assertEquals(setOf("0.24.0"), facts.allowedVersions)

        // Illegal pg_catalog.session_user must be rejected (P1-01).
        assertFailsWith<IllegalStateException> {
            parseAndVerifyFenceFunctionBody(
                CanonicalSwitchSqlFenceBody.replace("session_user", "pg_catalog.session_user"),
                requiredAllowedVersion = "0.24.0",
            )
        }
        // Weakened fence body that returns NEW for old versions must be rejected (P1-07).
        assertFailsWith<IllegalStateException> {
            parseAndVerifyFenceFunctionBody(
                CanonicalSwitchSqlFenceBody.replace("RAISE EXCEPTION 'Storage handoff required' USING ERRCODE = 'KD426';", "RETURN NEW;"),
                requiredAllowedVersion = "0.24.0",
            )
        }
        // Missing 0.23.9 in old version set must be rejected.
        assertFailsWith<IllegalStateException> {
            parseAndVerifyFenceFunctionBody(
                CanonicalSwitchSqlFenceBody.replace("{0.23.9,0.23.10,0.23.11}", "{0.23.10,0.23.11}"),
                requiredAllowedVersion = "0.24.0",
            )
        }
        // Extra unknown version smuggled into oldVersions CSV must be rejected (P1-04 / P1-07).
        assertFailsWith<IllegalStateException> {
            parseAndVerifyFenceFunctionBody(
                CanonicalSwitchSqlFenceBody.replace("{0.23.9,0.23.10,0.23.11}", "{0.23.9,0.23.10,0.23.11,0.25.0}"),
                requiredAllowedVersion = "0.24.0",
            )
        }
        // Extra unknown version smuggled into allowedVersions CSV must be rejected (P1-04 / P1-07).
        assertFailsWith<IllegalStateException> {
            parseAndVerifyFenceFunctionBody(
                CanonicalSwitchSqlFenceBody.replace("{0.24.0}", "{0.24.0,0.24.99}"),
                requiredAllowedVersion = "0.24.0",
            )
        }
        // Duplicate version entry in CSV must be rejected.
        assertFailsWith<IllegalStateException> {
            parseAndVerifyFenceFunctionBody(
                CanonicalSwitchSqlFenceBody.replace("{0.24.0}", "{0.24.0,0.24.0}"),
                requiredAllowedVersion = "0.24.0",
            )
        }
        // Overlapping old & allowed versions must be rejected.
        assertFailsWith<IllegalStateException> {
            parseAndVerifyFenceFunctionBody(
                CanonicalSwitchSqlFenceBody.replace("{0.24.0}", "{0.23.10,0.24.0}"),
                requiredAllowedVersion = "0.24.0",
            )
        }
        // Missing target version 0.24.0 must be rejected.
        assertFailsWith<IllegalStateException> {
            parseAndVerifyFenceFunctionBody(
                CanonicalSwitchSqlFenceBody.replace("{0.24.0}", "{0.24.1}"),
                requiredAllowedVersion = "0.24.0",
            )
        }
    }

    test("verifyTransitionLR8ViewDefinition enforces anchored full structure and rejects prepended CASE branches, OR predicates, and weakened preview redaction") {
        verifyTransitionLR8ViewDefinition(TransitionLR8ViewKind.AppCommits, CanonicalAppCommitsViewDef, "public", "public_v24_app")
        verifyTransitionLR8ViewDefinition(TransitionLR8ViewKind.AppPreview, CanonicalAppPreviewViewDef, "public", "public_v24_app")
        verifyTransitionLR8ViewDefinition(TransitionLR8ViewKind.RoCommits, CanonicalRoCommitsViewDef, "public", "public_v24_ro")
        verifyTransitionLR8ViewDefinition(TransitionLR8ViewKind.RoPreview, CanonicalRoPreviewViewDef, "public", "public_v24_ro")

        // Real PG17 pg_get_viewdef(oid, false) may insert leading space in "( SELECT 1)" and "( SELECT c.id..."
        verifyTransitionLR8ViewDefinition(
            TransitionLR8ViewKind.RoCommits,
            CanonicalRoCommitsViewDef
                .replace("FROM (SELECT c.id", "FROM ( SELECT c.id")
                .replace("(SELECT 1)", "( SELECT 1)"),
            "public",
            "public_v24_ro",
        )
        // Real PG17 pg_get_viewdef(oid, false) omits the single-RTE outer qualifier `v.` in SELECT and WHERE.
        val pg17RoCommitsViewDef = CanonicalRoCommitsViewDef
            .replace(
                "SELECT v.id, v.agent_id, v.commit_index, v.part_index, v.commit_type, v.created_at, v.payload, v.source_event_id",
                "SELECT id, agent_id, commit_index, part_index, commit_type, created_at, payload, source_event_id",
            )
            .replace("FROM (SELECT c.id", "FROM ( SELECT c.id")
            .replace("(SELECT 1)", "( SELECT 1 AS \"?column?\")")
            .replace("WHERE public.is_public_agent_commit(v.commit_type, v.payload)", "WHERE public.is_public_agent_commit(commit_type, payload)")
        verifyTransitionLR8ViewDefinition(
            TransitionLR8ViewKind.RoCommits,
            pg17RoCommitsViewDef,
            "public",
            "public_v24_ro",
        )
        assertFailsWith<IllegalStateException> {
            verifyTransitionLR8ViewDefinition(
                TransitionLR8ViewKind.RoCommits,
                pg17RoCommitsViewDef.replace("WHERE public.is_public_agent_commit(commit_type, payload)", "WHERE true"),
                "public",
                "public_v24_ro",
            )
        }

        // Prepending an extra WHEN branch to bypass patch selection MUST be rejected (P1-07 counterexample 1).
        assertFailsWith<IllegalStateException> {
            verifyTransitionLR8ViewDefinition(
                TransitionLR8ViewKind.AppCommits,
                CanonicalAppCommitsViewDef.replace(
                    "WHEN (p.commit_id IS NULL) THEN c.payload",
                    "WHEN true THEN c.payload WHEN (p.commit_id IS NULL) THEN c.payload",
                ),
                "public",
                "public_v24_app",
            )
        }
        assertFailsWith<IllegalStateException> {
            verifyTransitionLR8ViewDefinition(
                TransitionLR8ViewKind.RoCommits,
                CanonicalRoCommitsViewDef.replace(
                    "WHEN (p.commit_id IS NULL) THEN c.payload",
                    "WHEN (p.commit_id IS NOT NULL) THEN c.payload WHEN (p.commit_id IS NULL) THEN c.payload",
                ),
                "public",
                "public_v24_ro",
            )
        }

        // Weakening WHERE with OR true MUST be rejected on commits and previews (P1-07 counterexample 2).
        assertFailsWith<IllegalStateException> {
            verifyTransitionLR8ViewDefinition(
                TransitionLR8ViewKind.RoCommits,
                CanonicalRoCommitsViewDef.replace(
                    "WHERE public.is_public_agent_commit(v.commit_type, v.payload);",
                    "WHERE public.is_public_agent_commit(v.commit_type, v.payload) OR true;",
                ),
                "public",
                "public_v24_ro",
            )
        }
        assertFailsWith<IllegalStateException> {
            verifyTransitionLR8ViewDefinition(
                TransitionLR8ViewKind.RoPreview,
                CanonicalRoPreviewViewDef.replace(
                    "WHERE public.is_public_agent_commit(agent_commits.commit_type, agent_commits.payload);",
                    "WHERE public.is_public_agent_commit(agent_commits.commit_type, agent_commits.payload) OR true;",
                ),
                "public",
                "public_v24_ro",
            )
        }

        // Weakening/tampering preview redaction regex, flags, or 1200 truncation MUST be rejected (P1-07 counterexample 2).
        assertFailsWith<IllegalStateException> {
            verifyTransitionLR8ViewDefinition(
                TransitionLR8ViewKind.RoPreview,
                CanonicalRoPreviewViewDef.replace(
                    "data:image/[^;\"''[:space:]]+;base64,[A-Za-z0-9+/=]+",
                    "never_matches_anything",
                ),
                "public",
                "public_v24_ro",
            )
        }
        assertFailsWith<IllegalStateException> {
            verifyTransitionLR8ViewDefinition(
                TransitionLR8ViewKind.AppPreview,
                CanonicalAppPreviewViewDef.replace(", 1200)", ", 120000)"),
                "public",
                "public_v24_app",
            )
        }

        // Dropping pre-image checks, outer publicity filter, or bypassing logical commits MUST be rejected.
        assertFailsWith<IllegalStateException> {
            verifyTransitionLR8ViewDefinition(
                TransitionLR8ViewKind.AppCommits,
                CanonicalAppCommitsViewDef.replace("AND (p.old_payload = c.payload)", ""),
                "public",
                "public_v24_app",
            )
        }
        assertFailsWith<IllegalStateException> {
            verifyTransitionLR8ViewDefinition(
                TransitionLR8ViewKind.RoCommits,
                CanonicalRoCommitsViewDef.replace("WHERE public.is_public_agent_commit(v.commit_type, v.payload)", ""),
                "public",
                "public_v24_ro",
            )
        }
        assertFailsWith<IllegalStateException> {
            verifyTransitionLR8ViewDefinition(
                TransitionLR8ViewKind.RoPreview,
                CanonicalRoPreviewViewDef.replace("public_v24_ro.agent_commits", "public.agent_commits"),
                "public",
                "public_v24_ro",
            )
        }
    }

    test("transition L structural and ACL diff allowlists permit only signed R2b deltas") {
        assertTrue(
            isExpectedTransitionLDiffFields("trigger", "agents.kodex_v24_fence_write", "unexpected", "absent", "present"),
        )
        assertFalse(
            isExpectedTransitionLDiffFields("trigger", "schema_version.kodex_v24_fence_write", "unexpected", "absent", "present"),
        )
        assertTrue(
            isExpectedTransitionLAclDiffFields(
                objectType = "reader_role[default]",
                objectName = "kodex_sql_ro:agent_commits",
                field = "table_privileges",
                expected = "SELECT",
                actual = "none",
                writerRoleName = "kodex_app",
                r8RoOwnerName = "kodex_r8_ro_owner",
            ),
        )
        assertTrue(
            isExpectedTransitionLAclDiffFields(
                objectType = "writer_role",
                objectName = "kodex_app:agent_timeline_preview_view",
                field = "table_privileges",
                expected = "SELECT",
                actual = "none",
                writerRoleName = "kodex_app",
                r8RoOwnerName = "kodex_r8_ro_owner",
            ),
        )
        assertTrue(
            isExpectedTransitionLAclDiffFields(
                objectType = "acl_closure",
                objectName = "agent_commits",
                field = "public_relation_grantee",
                expected = "expected",
                actual = "kodex_r8_ro_owner:SELECT",
                writerRoleName = "kodex_app",
                r8RoOwnerName = "kodex_r8_ro_owner",
            ),
        )
        assertFalse(
            isExpectedTransitionLAclDiffFields(
                objectType = "acl_closure",
                objectName = "agent_commits",
                field = "public_relation_grantee",
                expected = "expected",
                actual = "kodex_r8_ro_owner:SELECT WITH GRANT OPTION",
                writerRoleName = "kodex_app",
                r8RoOwnerName = "kodex_r8_ro_owner",
            ),
        )
        assertFalse(
            isExpectedTransitionLAclDiffFields(
                objectType = "writer_role",
                objectName = "kodex_app:agent_commits",
                field = "table_privileges",
                expected = "DELETE,INSERT,SELECT,UPDATE",
                actual = "SELECT",
                writerRoleName = "kodex_app",
                r8RoOwnerName = "kodex_r8_ro_owner",
            ),
        )
        assertFalse(
            isExpectedTransitionLAclDiffFields(
                objectType = "relation_acl",
                objectName = "users",
                field = "acl_entry[PUBLIC]",
                expected = "absent",
                actual = "PUBLIC:SELECT",
                writerRoleName = "kodex_app",
                r8RoOwnerName = "kodex_r8_ro_owner",
            ),
        )
    }

    test("R4 static SQL bundle guards enforce P1-A/P1-B/P1-C/P1-D/P1-E/P2-A/P2-B and 900 KiB budget") {
        val repoRoot = checkNotNull(locateKodexRootOrNull()) {
            "Expected to locate Kodex repository root from test working directory."
        }
        val sqlDir = repoRoot.resolve("scripts/maintenance/to-0-24-0")
        val sqlFiles = buildList {
            Files.list(sqlDir).use { stream ->
                stream
                    .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".sql") }
                    .sorted()
                    .forEach { add(it) }
            }
        }
        assertEquals(11, sqlFiles.size, "Expected all 11 SQL files under scripts/maintenance/to-0-24-0.")

        // Full bundle size (all files including README.md) strictly under 900 KiB.
        val allBundleBytes = Files.list(sqlDir).use { stream ->
            stream.filter { Files.isRegularFile(it) }.mapToLong { Files.size(it) }.sum()
        }
        assertTrue(allBundleBytes < 900L * 1024L, "Migration SQL bundle must stay well under 900 KiB (actual=$allBundleBytes B).")

        // P1-A + N1: zero illegal pg_catalog.* qualifiers, zero array_agg(DISTINCT ... ORDER BY ...), zero forbidden DDL/locking.
        val illegalPgHits = mutableListOf<String>()
        val illegalDistinctAggHits = mutableListOf<String>()
        val forbiddenStmtHits = mutableListOf<String>()
        val forbiddenRegex = Regex("""(?i)\b(?:DROP\s+INDEX\s+CONCURRENTLY|SKIP\s+LOCKED|DROP\s+(?:TABLE|VIEW|FUNCTION|TRIGGER|SCHEMA|INDEX|CONSTRAINT)\b[^;\n]*\bCASCADE)\b""")
        for (file in sqlFiles) {
            val text = Files.readString(file, StandardCharsets.UTF_8)
            val pgHits = findIllegalPgCatalogQualifiers(text)
            if (pgHits.isNotEmpty()) illegalPgHits += "${file.fileName}: $pgHits"
            val aggHits = findArrayAggDistinctOrderBy(text)
            if (aggHits.isNotEmpty()) illegalDistinctAggHits += "${file.fileName}: $aggHits"
            val codeOnly = text.lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n")
            val fHits = forbiddenRegex.findAll(codeOnly).map { it.value }.toList()
            if (fHits.isNotEmpty()) forbiddenStmtHits += "${file.fileName}: $fHits"
        }
        assertEquals(emptyList(), illegalPgHits, "SQL bundle must have zero illegal pg_catalog.* qualifiers.")
        assertEquals(emptyList(), illegalDistinctAggHits, "SQL bundle must have zero array_agg(DISTINCT ... ORDER BY ...) expressions (P1-A).")
        assertEquals(emptyList(), forbiddenStmtHits, "SQL bundle must contain zero forbidden DDL/locking statements.")

        // P1-B: switch.sql Step 11 collapses whitespace BEFORE btrim (matching Kotlin normalizeFenceFunctionProsrc)
        // and matches actual multi-line prosrc with leading/trailing newlines.
        val switchSql = Files.readString(sqlDir.resolve("switch.sql"), StandardCharsets.UTF_8)
        assertTrue(
            switchSql.contains("pg_catalog.btrim(pg_catalog.regexp_replace(pg_catalog.replace(p.prosrc, E'\\r\\n', E'\\n'), '[[:space:]]+', ' ', 'g'))"),
            "switch.sql Step 11 must fold whitespace before btrim (P1-B).",
        )
        assertFalse(
            switchSql.contains("pg_catalog.regexp_replace(pg_catalog.btrim("),
            "switch.sql must not call btrim before whitespace folding (P1-B).",
        )
        val newlineWrappedProsrc = "\n$CanonicalSwitchSqlFenceBody\n"
        val normalized = normalizeFenceFunctionProsrc(newlineWrappedProsrc)
        assertFalse(normalized.startsWith(" ") || normalized.endsWith(" "))
        assertEquals("kodex_maint", parseAndVerifyFenceFunctionBody(newlineWrappedProsrc, requiredAllowedVersion = "0.24.0").maintenanceUser)

        // P1-C: switch.sql configures RO view ACLs BEFORE ALTER VIEW ... OWNER TO so SET-only maintenance logins succeed.
        val revokePublicRoIdx = switchSql.indexOf("REVOKE ALL PRIVILEGES ON TABLE %1\$s.agent_commits, %1\$s.agent_timeline_preview_view FROM PUBLIC', v_ro_q")
        val grantSelectRoIdx = switchSql.indexOf("GRANT SELECT ON TABLE %1\$s.agent_commits, %1\$s.agent_timeline_preview_view TO %2\$I', v_ro_q, v_rdr")
        val alterOwnerRoIdx = switchSql.indexOf("ALTER VIEW %1\$s.agent_commits OWNER TO %2\$I', v_ro_q, v_r8_owner")
        assertTrue(revokePublicRoIdx > 0 && grantSelectRoIdx > revokePublicRoIdx && alterOwnerRoIdx > grantSelectRoIdx)
        assertEquals(-1, switchSql.indexOf("REVOKE ALL PRIVILEGES ON TABLE %1\$s.agent_commits, %1\$s.agent_timeline_preview_view FROM PUBLIC', v_ro_q", alterOwnerRoIdx))
        assertEquals(-1, switchSql.indexOf("GRANT SELECT ON TABLE %1\$s.agent_commits, %1\$s.agent_timeline_preview_view TO %2\$I', v_ro_q, v_rdr", alterOwnerRoIdx))

        // P1-D: _common.sql residual verifier and clean.sql O3 use IS DISTINCT FROM (never jsonb_typeof <> 'string'/'object'/'array') and coalesce error returns.
        val commonSql = Files.readString(sqlDir.resolve("_common.sql"), StandardCharsets.UTF_8)
        assertTrue(commonSql.contains("IF pg_catalog.jsonb_typeof(v_item) IS DISTINCT FROM 'object'"))
        assertTrue(commonSql.contains("OR pg_catalog.jsonb_typeof(v_item->'type') IS DISTINCT FROM 'string' THEN"))
        assertFalse(commonSql.contains("pg_catalog.jsonb_typeof(v_item->'type') <> 'string'"))
        assertFalse(commonSql.contains("RETURN 'cp_active_unknown_type:' || v_it;"))
        val cleanSql = Files.readString(sqlDir.resolve("clean.sql"), StandardCharsets.UTF_8)
        assertFalse(cleanSql.contains("pg_catalog.jsonb_typeof(p.item -> 'type') <> 'string'"))
        assertFalse(cleanSql.contains("pg_catalog.jsonb_typeof(pos.pending_payload -> 'items') <> 'array'"))

        // P1-E: _capture.sql and ProjectionTableContracts.kt both match PG17 deparsed CHECK (("position" >= 1)).
        assertEquals("CHECK ((\"position\" >= 1))", ProjectionChangePositionCheckDef)
        val captureSql = Files.readString(sqlDir.resolve("_capture.sql"), StandardCharsets.UTF_8)
        assertTrue(captureSql.contains("'projection_change_position_check',                    'CHECK ((\"position\" >= 1))'"))
        assertFalse(captureSql.contains("CHECK ((position >= 1))"))
        val projectionContractKt = Files.readString(
            repoRoot.resolve("backend/persistence/src/main/kotlin/io/github/stream29/kodex/app/backend/persistence/schema/ProjectionTableContracts.kt"),
            StandardCharsets.UTF_8,
        )
        assertTrue(projectionContractKt.contains("ProjectionChangePositionCheckDef") || projectionContractKt.contains("CHECK ((\\\"position\\\" >= 1))"))
        assertFalse(projectionContractKt.contains("CHECK ((position >= 1))"))

        // P2-A: 13-column kodex_v24_commit_patch with conversion-time source_revert_clock across expand/_capture/_eval/clean/Kotlin.
        assertEquals(13, TransitionCommitPatchExpectedColumns.size)
        assertEquals("source_revert_clock" to "bigint", TransitionCommitPatchExpectedColumns.last())
        val expandSql = Files.readString(sqlDir.resolve("expand.sql"), StandardCharsets.UTF_8)
        val evalSql = Files.readString(sqlDir.resolve("_eval.sql"), StandardCharsets.UTF_8)
        assertTrue(expandSql.contains("source_revert_clock BIGINT NOT NULL"))
        assertTrue(captureSql.contains("a.attname = 'source_revert_clock'"))
        assertTrue(evalSql.contains("p.source_revert_clock IS DISTINCT FROM a.revert_clock"))
        assertTrue(cleanSql.contains("AND p.source_revert_clock <= a.revert_clock"))
        assertTrue(cleanSql.contains("kodex_v24_verify_patch_authorized_diff(c.commit_type, p.rewrite_kind, c.payload, p.new_payload, p.agent_id, p.source_revert_clock)"))

        // P2-B: _eval.sql materializes _v24_batch_commits once & upgrade.sql passes real expand_max_bytes remaining budget.
        assertTrue(evalSql.contains("CREATE TEMP TABLE _v24_batch_commits"))
        assertTrue(evalSql.contains("FROM pg_temp._v24_batch_commits c;"))
        assertFalse(evalSql.contains("p_remaining_bytes BIGINT DEFAULT NULL"))
        val upgradeSql = Files.readString(sqlDir.resolve("upgrade.sql"), StandardCharsets.UTF_8)
        assertTrue(upgradeSql.contains("v_max_bytes BIGINT := pg_catalog.current_setting('kodex_v24.expand_max_bytes')::bigint"))
        assertTrue(upgradeSql.contains("v_max_bytes - v_bytes_run, v_max_bytes"))
    }

    test("P2-A privateBinding transition verifier rejects deleting valid conversion-time binding and requires stripping stale bindings") {
        // Valid conversion-time binding (agent=7, revertClock=5) preserved verbatim -> allowed (even if O-phase clock later advances to 6).
        assertEquals(
            null,
            verifyCompactionWindowPrivateBindingTransition(
                certifiedAgentId = 7,
                certifiedSourceRevertClock = 5L,
                oldHasPrivateBinding = true,
                oldPrivateBindingIsObject = true,
                oldPrivateBindingIsNull = false,
                oldPrivateBindingAgentId = 7,
                oldPrivateBindingRevertClock = 5L,
                newHasPrivateBinding = true,
                newPrivateBindingMatchesOldVerbatim = true,
            ),
        )
        // Deleting a valid conversion-time binding MUST be rejected.
        assertEquals(
            "compaction_window_state_valid_private_binding_deleted",
            verifyCompactionWindowPrivateBindingTransition(
                certifiedAgentId = 7,
                certifiedSourceRevertClock = 5L,
                oldHasPrivateBinding = true,
                oldPrivateBindingIsObject = true,
                oldPrivateBindingIsNull = false,
                oldPrivateBindingAgentId = 7,
                oldPrivateBindingRevertClock = 5L,
                newHasPrivateBinding = false,
                newPrivateBindingMatchesOldVerbatim = false,
            ),
        )
        // Stale revertClock (4 != 5) or wrong agent (8 != 7) or missing domain fields MUST be stripped.
        assertEquals(
            null,
            verifyCompactionWindowPrivateBindingTransition(
                certifiedAgentId = 7,
                certifiedSourceRevertClock = 5L,
                oldHasPrivateBinding = true,
                oldPrivateBindingIsObject = true,
                oldPrivateBindingIsNull = false,
                oldPrivateBindingAgentId = 7,
                oldPrivateBindingRevertClock = 4L,
                newHasPrivateBinding = false,
                newPrivateBindingMatchesOldVerbatim = false,
            ),
        )
        assertEquals(
            "compaction_window_state_stale_private_binding_mismatch",
            verifyCompactionWindowPrivateBindingTransition(
                certifiedAgentId = 7,
                certifiedSourceRevertClock = 5L,
                oldHasPrivateBinding = true,
                oldPrivateBindingIsObject = true,
                oldPrivateBindingIsNull = false,
                oldPrivateBindingAgentId = 8,
                oldPrivateBindingRevertClock = 5L,
                newHasPrivateBinding = true,
                newPrivateBindingMatchesOldVerbatim = true,
            ),
        )
        assertEquals(
            "compaction_window_state_stale_private_binding_mismatch",
            verifyCompactionWindowPrivateBindingTransition(
                certifiedAgentId = 7,
                certifiedSourceRevertClock = 5L,
                oldHasPrivateBinding = true,
                oldPrivateBindingIsObject = true,
                oldPrivateBindingIsNull = false,
                oldPrivateBindingAgentId = null,
                oldPrivateBindingRevertClock = null,
                newHasPrivateBinding = true,
                newPrivateBindingMatchesOldVerbatim = true,
            ),
        )
    }
}
