package io.github.stream29.kodex.frontend.webshell

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebShellOperatorsTest {
    private val scope = "https://kodex.example.invalid/app/"
    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)
    private val shaC = "c".repeat(64)
    private val shaD = "d".repeat(64)
    private val validUuid = "12345678-1234-5678-9abc-def012345678"

    private fun sampleModel(assets: List<WebAssetRecord>): WebShellModel = WebShellModel(
        schema = SHELL_SCHEMA_VERSION,
        rendererVersion = CURRENT_RENDERER_VERSION,
        protocol = "0.23.10",
        assets = assets,
        templateHash = shaB,
        workerHash = shaC,
    )

    @Test
    fun canonicalModelEncodingAndManifestStructuralGuards() {
        val gate = WebAssetRecord("gate-script", "browser-auth.js", "browser-auth.js?h=$shaA", shaA, 128L, "text/javascript", "immutable-sw-startup")
        val mermaid = WebAssetRecord("mermaid-engine", "kodex-mermaid.js", "kodex-mermaid.js?h=$shaD", shaD, 512L, "text/javascript", "immutable-sw-startup")
        val model = sampleModel(listOf(gate, mermaid))
        val encoded = encodeCanonicalModel(model)
        val expected = """{"schema":1,"rendererVersion":"2","protocol":"0.23.10","assets":[{"role":"gate-script","path":"browser-auth.js","url":"browser-auth.js?h=$shaA","sha256":"$shaA","bytes":128,"mime":"text/javascript","policy":"immutable-sw-startup"},{"role":"mermaid-engine","path":"kodex-mermaid.js","url":"kodex-mermaid.js?h=$shaD","sha256":"$shaD","bytes":512,"mime":"text/javascript","policy":"immutable-sw-startup"}],"templateHash":"$shaB","workerHash":"$shaC"}"""
        assertEquals(expected, encoded)

        val valid = validateManifestStructure(shaA, shaD, model, scope, requireIndexSha = true, requireProtocolVersion = true)
        assertNotNull(valid)
        assertTrue(verifyManifestReleaseDigest(valid, shaA))
        assertFalse(verifyManifestReleaseDigest(valid, shaB))
        assertTrue(hasExactFingerprintQuery(gate.url, shaA, scope))
        assertFalse(hasExactFingerprintQuery("browser-auth.js?h=$shaB", shaA, scope))
        assertFalse(hasExactFingerprintQuery("https://evil.example.invalid/app/browser-auth.js?h=$shaA", shaA, scope))

        // Unsorted asset order rejected.
        assertNull(validateManifestStructure(shaA, shaD, sampleModel(listOf(mermaid, gate)), scope))
        // Path traversal / unsafe path rejected.
        assertNull(validateManifestStructure(shaA, shaD, sampleModel(listOf(gate.copy(path = "../escape.js"))), scope))
        assertNull(validateManifestStructure(shaA, shaD, sampleModel(listOf(gate.copy(url = "https://other.invalid/browser-auth.js"))), scope))
        // Bad Mermaid policy/query rejected.
        assertNull(validateManifestStructure(shaA, shaD, sampleModel(listOf(gate, mermaid.copy(policy = "immutable-sw-lazy"))), scope))
        // Missing indexSha256 when required rejected.
        assertNull(validateManifestStructure(shaA, null, model, scope, requireIndexSha = true))
        // Wrong schema rejected.
        assertNull(validateManifestStructure(shaA, shaD, model.copy(schema = 2), scope))
        // Embedded manifest extraction ignores empty `{}` and extracts valid release.
        assertNull(extractEmbeddedManifestRelease("""<script id="kodex-shell-manifest" type="application/json">{}</script>"""))
        assertEquals(shaA, extractEmbeddedManifestRelease("""<script id="kodex-shell-manifest" type="application/json">{"release":"$shaA"}</script>"""))
        // SRI matches exact 32-byte digest.
        val zeroDigest = ByteArray(32)
        val sri = formatSriSha256(zeroDigest)
        assertTrue(matchesSriSha256(sri, zeroDigest))
        assertFalse(matchesSriSha256(sri, ByteArray(32) { 1 }))
    }

    @Test
    fun originsPathsStaticOriginAndSemverBounds() {
        assertEquals("https://kodex.example.invalid/app", normalizeBaseUrl("https://kodex.example.invalid/app/browser-auth.js?h=$shaA"))
        assertEquals("kodex-shell-v1-obj:%2Fapp%2F", shellCacheNames("/app/").objects)
        assertEquals("https://assets.example.invalid", canonicalStaticOrigin("https://assets.example.invalid"))
        assertNull(canonicalStaticOrigin("http://assets.example.invalid"))
        assertNull(canonicalStaticOrigin("https://assets.example.invalid/sub"))
        assertNull(canonicalStaticOrigin("https://assets.example.invalid:0"))
        assertTrue(shouldInterceptNavigationPath("https://kodex.example.invalid/app/", scope))
        assertTrue(shouldInterceptNavigationPath("https://kodex.example.invalid/app/index.html", scope))
        assertFalse(shouldInterceptNavigationPath("https://kodex.example.invalid/app/?device=ABCD-1234", scope))
        assertFalse(shouldInterceptNavigationPath("https://kodex.example.invalid/other/", scope))
        assertTrue(mimeMatches("application/javascript; charset=utf-8", "text/javascript"))
        assertTrue(mimeMatches("application/font-sfnt", "font/ttf"))

        // Arbitrary-length canonical three-part decimal semver (exceeding Long/Double precision!).
        val bigA = "999999999999999999999999.0.9"
        val bigB = "999999999999999999999999.0.10"
        assertEquals(-1, compareCanonicalSemver(bigA, bigB))
        assertEquals(1, compareCanonicalSemver(bigB, bigA))
        assertEquals(0, compareCanonicalSemver("0.23.10", "0.23.10"))
        assertNull(compareCanonicalSemver("0.23.01", "0.23.1"))
        assertNull(compareCanonicalSemver("0.23.10-rc1", "0.23.10"))
        assertEquals("0.23.10", parseVersionText("0.23.10\n"))
        assertNull(parseVersionText("0.23.10\r\n"))
        assertNull(parseVersionText("0.23.10"))

        // Candidate verdicts: strict ascending upgrade vs prompt-only on same-version/downgrade/mismatch.
        assertEquals(CandidateVerdict.UPGRADE, evaluateProductionCandidate("0.23.9", shaA, "0.23.10", "0.23.10", shaB, shaB).verdict)
        assertEquals("same-version-different-release", evaluateProductionCandidate("0.23.10", shaA, "0.23.10", "0.23.10", shaB).reason)
        assertEquals("downgrade", evaluateProductionCandidate("0.24.0", shaA, "0.23.10", "0.23.10", shaB).reason)
        assertEquals("header-manifest-mismatch", evaluateProductionCandidate("0.23.9", shaA, "0.23.10", "0.23.10", shaB, shaC).reason)
        assertEquals("protocol-without-release-change", evaluateProductionCandidate("0.23.9", shaA, "0.23.10", "0.23.10", shaA).reason)
    }

    @Test
    fun contradictoryReceiptsEpochGcInterleavingPostConfirmRevocationAndEmailStaleness() {
        // Prepare-update receipts.
        val okPrep = PrepareUpdateReceipt("prepare-update-result", true, true, shaB, "0.23.10")
        assertTrue(isPrepareUpdateCommittedForTarget(okPrep, shaB, "0.23.10"))
        assertFalse(isPrepareUpdateCommittedForTarget(okPrep.copy(committed = false), shaB, "0.23.10"))
        assertFalse(isPrepareUpdateCommittedForTarget(okPrep.copy(pointerSafe = false), shaB, "0.23.10"))
        assertFalse(isPrepareUpdateCommittedForTarget(okPrep.copy(serverRelease = shaC), shaB, "0.23.10"))
        assertFalse(isPrepareUpdateCommittedForTarget(okPrep.copy(protocol = "0.23.9"), shaB, "0.23.10"))

        // Revalidate-release receipts: contradictory combinations rejected!
        assertTrue(isRevalidatedForAutoReload(RevalidateReleaseReceipt("revalidate-release-result", true, true, shaB, null, "revoked"), shaB))
        assertFalse(isRevalidatedForAutoReload(RevalidateReleaseReceipt("revalidate-release-result", true, true, shaB, shaA, "revoked"), shaB))
        assertFalse(isRevalidatedForAutoReload(RevalidateReleaseReceipt("revalidate-release-result", true, false, shaB, null, "revoked"), shaB))
        assertFalse(isRevalidatedForAutoReload(RevalidateReleaseReceipt("revalidate-release-result", false, true, shaC, shaB, "already-current"), shaB))
        assertTrue(isRevalidatedForAutoReload(RevalidateReleaseReceipt("revalidate-release-result", false, true, shaB, null, "no-current"), shaB))
        assertFalse(isRevalidatedForAutoReload(RevalidateReleaseReceipt("revalidate-release-result", false, true, shaB, shaA, "no-current"), shaB))

        // Pointer epoch & GC interleaving.
        assertTrue(canCommitStagedRelease(epochBefore = 3L, epochNow = 3L, currentNow = shaA, targetRelease = shaB))
        assertFalse(canCommitStagedRelease(epochBefore = 3L, epochNow = 4L, currentNow = shaC, targetRelease = shaB))
        assertTrue(canCommitStagedRelease(epochBefore = 3L, epochNow = 4L, currentNow = shaB, targetRelease = shaB))
        assertFalse(canRevokeStalePointer(epochBefore = 3L, epochNow = 4L, freshRelease = shaB, currentNow = shaA))
        assertEquals(setOf(shaA, shaB, shaC), computeGcProtectedReleases(shaA, setOf(shaB, "bad"), listOf(shaC)))

        // Post-confirmation revocation & late email-code reply after email edit.
        assertTrue(isAutoNavigationStillValid(7L, 7L, false, "d1", "d1", 1L, 1L, 2L, 2L, true, true))
        assertFalse(isAutoNavigationStillValid(7L, 7L, true, "d1", "d1", 1L, 1L, 2L, 2L, true, true))
        assertFalse(isAutoNavigationStillValid(7L, 7L, false, "d1", "d1", 1L, 2L, 2L, 2L, true, true))
        assertTrue(isEmailCodeReplyFresh(4L, 4L, "a@b.co", "a@b.co"))
        assertFalse(isEmailCodeReplyFresh(3L, 4L, "a@b.co", "a@b.co"))
        assertFalse(isEmailCodeReplyFresh(4L, 4L, "a@b.co", "c@b.co"))
    }

    @Test
    fun pushClickTargetBoundariesAndBoundedDiagnosticsRedaction() {
        val target = parsePushQuestionFragmentToken("2147483647:$validUuid:9999999999999999999")
        assertNotNull(target)
        assertEquals("2147483647:$validUuid:9999999999999999999", formatPushQuestionToken(target))
        assertNull(parsePushQuestionFragmentToken("2147483648:$validUuid:1"))
        assertNull(parsePushQuestionFragmentToken("01:$validUuid:1"))
        assertNull(parsePushQuestionFragmentToken("0:$validUuid:0"))
        assertNull(parsePushQuestionFragmentToken("0:$validUuid:10000000000000000000"))
        assertNull(parsePushQuestionTarget(-1, validUuid, "1"))

        // Privacy-preserving paired title/body fallback.
        val generic = resolvePushNotificationDisplay("Title", "\u3000\uFEFF ")
        assertTrue(generic.generic)
        assertEquals("Kodex", generic.title)
        val custom = resolvePushNotificationDisplay("  Agent ", " Needs input ")
        assertFalse(custom.generic)
        assertEquals("  Agent ", custom.title)
        assertEquals(1 to PushWindowReply.FOCUS_ONLY, selectPushWindowIndex(listOf(PushWindowReply.SKIP, PushWindowReply.FOCUS_ONLY, PushWindowReply.DELIVER)))
        assertNull(selectPushWindowIndex(listOf(PushWindowReply.SKIP, PushWindowReply.SKIP)))
        assertEquals(PushWindowReply.DELIVER, parsePushWindowReply("unexpected"))

        // Bounded bytes & diagnostic redaction.
        assertContentEquals(byteArrayOf(1, 2, 3), concatBoundedChunks(listOf(byteArrayOf(1, 2), byteArrayOf(3)), 3))
        assertFailsWith<IllegalStateException> { concatBoundedChunks(listOf(byteArrayOf(1, 2), byteArrayOf(3)), 2) }
        val leaked = "Bearer secret.tok password=\"s3cr3t\" code=00123456 user@example.com ?token=abc123"
        val safe = redactDiagnosticText(leaked, setOf("s3cr3t"))
        assertFalse("secret.tok" in safe || "s3cr3t" in safe || "00123456" in safe || "user@example.com" in safe || "abc123" in safe)
        assertTrue(resolveBoundedPortReply(timedOut = true, raw = "x").timedOut)
    }
}
