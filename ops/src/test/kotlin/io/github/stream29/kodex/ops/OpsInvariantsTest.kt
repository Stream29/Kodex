package io.github.stream29.kodex.ops
import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.*
val opsInvariantsTest by testSuite {
    test("sql step whitelist, pg guard, digests, oss headers and cmd arg invariants") {
        assertTrue(sqlStepEntry("expand") == "expand.sql" && sqlStepEntry("contract") == "contract.sql" && runCatching { sqlStepEntry("../evil") }.isFailure && runCatching { requireSafeIdent("kodex;drop", "user") }.isFailure && "system_identifier::text" in pgIdentityGuard("123456", 10L, "kodex", "maint", "public", 2200L) && "0".repeat(64).let { h -> validateSqlVars("expand", listOf("operation_id=op-1", "baseline_fn_digest=$h", "batch_lock_timeout=5s", "wait_writers_timeout_seconds=120"), mapOf("expected_db" to "kodex")).contains("batch_lock_timeout=5s") && listOf(listOf("operation_id=op-1"), listOf("operation_id=op-1", "baseline_fn_digest=$h", "window_budget=60"), listOf("operation_id=op-1", "baseline_fn_digest=$h", "r8_owner=x"), listOf("operation_id=op-1", "baseline_fn_digest=$h", "expected_db=other")).all { runCatching { validateSqlVars("expand", it, emptyMap()) }.isFailure } })
        assertTrue("ghcr.io/stream29/kodex-cloud:0.23.10".let { r -> sha256Hex("abc".encodeToByteArray()) == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad" && isGhcrTagAbsent("ERROR: $r: not found", r) && isGhcrTagAbsent("$r: MANIFEST_UNKNOWN", r) && listOf("ERROR: context \"x\" not found", "ERROR: 404 not found", "$r: 403 denied", "ERROR: ${r}0: not found", "$r: failed to fetch oauth token: status: 404").none { isGhcrTagAbsent(it, r) } && parseOpts(listOf("--mode", "delete", "--deployment", "kodex-bridge"))["deployment"] == listOf("kodex-bridge") })
        assertTrue(isOssWebAsset("app.wasm") && isOssWebAsset("app.mjs") && !isOssWebAsset("sw.js") && encodeOssKey("web/a/cafe\u0301 100% ~_-.js") == "web/a/cafe%CC%81%20100%25%20~_-.js")
        assertFails { mergeAccountLine("other:x:10001:10001::/:/sbin/nologin\n", "kodex:x:10001:10001:Kodex:/var/lib/kodex:/usr/sbin/nologin", "10001", 2) }
        fun h(cc: String = "public, max-age=31536000, immutable", ct: String = "application/wasm", ce: String? = "gzip", len: String = "\"12\"", ex: String = ""): String =
            """{"Header":{"Cache-Control":["$cc"],"Content-Type":["$ct"],${ce?.let { "\"Content-Encoding\":[\"$it\"]," }.orEmpty()}"Content-Length":[$len]$ex}}""" + "\n\n0.012(s) elapsed\n"
        fun p(s: String, ct: String = "application/wasm", ce: String? = "gzip", l: Boolean = false) = parseOssHead(s, ct, ce, l)
        "application/gzip".let { g -> assertTrue(p(h(ex = ""","Content-Md5":["abc=="],"X-O":["a","b"]""")) == 12L to "abc==" && p(h(ct = g, ce = null), g, null) != null && p(h(ct = g, ce = "gzip"), g, null) == null) }
        "text/javascript; charset=utf-8".let { j -> assertTrue(p(h(ct = "TEXT/JAVASCRIPT ; CHARSET = UTF-8"), j) != null && p(h(ct = "text/javascript"), j) == null && p(h(ct = "text/javascript"), j, l = true) != null) }
        for (s in listOf(h(cc = "public, immutable"), h(cc = "public, immutable, max-age=31536000"), h(ct = "application/wasm; x=1"), h(ce = "gzip, br"), h(len = "12"), "Cache-Control: public\n",
            h(ex = ""","content-type":["application/wasm"]"""), h(ce = "br", ex = ""","Content-Encoding":["gzip"]"""), """{"Header":{"Cache-Control":["bad"]},${h().substring(1)}""")) assertNull(p(s), s)
        for (x in listOf("NaN", "Infinity", "01", "bare", "\"a\",")) assertNull(p(h(ex = ""","X":[$x]""")), x)
        for (ct in listOf("application/javascript", "text/javascript; charset=latin1", "text/javascript; charset=utf-8; a=1")) assertNull(p(h(ct = ct), "text/javascript; charset=utf-8", l = true), ct)
        fun e(vararg ex: String, c: String = "404", code: String = "NoSuchKey") = (listOf("Error: operation error HeadObject: Error returned by Service.", "Http Status Code: $c.", "Error Code: $code.") + ex).joinToString("\n")
        assertTrue(isOssHeadMissing("\n0.02(s) elapsed\n", e("Request Id: r1.").replace("\n", " \r\n") + " \r\n") && isOssHeadMissing("", e(code = "NotFound")) && !isOssHeadMissing("{}\n0.1(s) elapsed", e()))
        for (m in listOf("Error: config not found", e(c = "403", code = "AccessDenied"), e(code = "NoSuchBucket"), e("Error Code: NotFound."), e("Message: InvalidAccessKeyId."),
            e("Message: Http Status Code: 501."), "${e().substringBefore('\n')}\nError Code: NoSuchKey.\nMessage: AccessDenied.\nHttp Status Code: 404.")) assertFalse(isOssHeadMissing("", m), m)
        val gz = gzipBytes("hello-oss".encodeToByteArray()).also { assertEquals("hello-oss", gunzipOssBytes(it).decodeToString()) }
        for (b in listOf("plain-text-not-gzip".encodeToByteArray(), gz.copyOf(gz.size - 1), gz + byteArrayOf(0), gz + gz, gz.clone().also { it[3] = (it[3].toInt() or 0x20).toByte() })) assertFails { gunzipOssBytes(b) }
    }
}
