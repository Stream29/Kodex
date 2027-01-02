package io.github.stream29.kodex.ops
import de.infix.testBalloon.framework.core.testSuite
import java.net.http.*
import java.nio.file.*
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
        assertTrue(isOssHeadMissing("\n0.02(s) elapsed\n", e("Request Id: 6B390E5116F5FB3132DC6B39.", "Message: The specified key does not exist..", "EC: 0026-00000001.", "Timestamp: 2027-01-02 14:48:49 +0000 UTC.", "Request Endpoint: HEAD https://stream0-kodex-static-sh.oss-cn-shanghai.aliyuncs.com/web/a13c/kodex-web.js.").replace("\n", " \r\n") + " \r\n") && isOssHeadMissing("", e(code = "NotFound")) && !isOssHeadMissing("{}\n0.1(s) elapsed", e()))
        for (m in listOf("Error: config not found", e(c = "403", code = "AccessDenied"), e(code = "NoSuchBucket"), e("Error Code: NotFound."), e("Message: InvalidAccessKeyId."),
            e("Timestamp: 2027-01-02 14:48:49 +0800 UTC."), e("Request Endpoint: POST https://b.oss.example.com/a"), e("Request Endpoint: HEAD https://b.oss.example.com/a?x=1"), e("Request Endpoint: HEAD https://b.oss.example.com/a/../b"), e("Request Endpoint: HEAD https://b.oss.example.com/a%ZZ"),
            e("Message: Http Status Code: 501."), "${e().substringBefore('\n')}\nError Code: NoSuchKey.\nMessage: AccessDenied.\nHttp Status Code: 404.")) assertFalse(isOssHeadMissing("", m), m)
        val gz = gzipBytes("hello-oss".encodeToByteArray()).also { assertEquals("hello-oss", gunzipOssBytes(it).decodeToString()) }
        for (b in listOf("plain-text-not-gzip".encodeToByteArray(), gz.copyOf(gz.size - 1), gz + byteArrayOf(0), gz + gz, gz.clone().also { it[3] = (it[3].toInt() or 0x20).toByte() })) assertFails { gunzipOssBytes(b) }
    }
    test("dockerfile workdir contract and ghcr anonymous http readback") {
        val df = Files.readAllLines(Path.of("../deploy/docker/Dockerfile.jvm")).map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }.map { l -> l.split(Regex("[ \\t]+"), limit = 2).let { it[0].uppercase() to it.getOrElse(1) { "" } } }
        val jarCopyIdx = df.indices.single { df[it].first == "COPY" && "app.jar" in df[it].second }
        assertTrue(df[jarCopyIdx].second == "--chown=10001:10001 --chmod=0444 app.jar /opt/kodex/app.jar" && df[jarCopyIdx - 1] == ("WORKDIR" to "/opt/kodex") && df.last { it.first == "WORKDIR" }.second == "/var/lib/kodex" && df.last { it.first == "USER" }.second == "10001:10001" && df.none { it.first == "RUN" })
        assertEquals(listOf("sub/kodex-cloud_1.a--b", "a".repeat(246)), listOf(parseGhcrStream29Pkg("ghcr.io/stream29/sub/kodex-cloud_1.a--b"), parseGhcrStream29Pkg("ghcr.io/stream29/${"a".repeat(246)}")))
        for (badRepo in listOf("ghcr.io/stream29/Kodex", "ghcr.io/stream29/", "ghcr.io/stream29/../x", "ghcr.io/stream29/a//b", "ghcr.io/stream29/a?q=1", "ghcr.io/stream29/a#f", "ghcr.io/stream29/a:1", "ghcr.io/stream29/a@sha256:${"0".repeat(64)}", "ghcr.io/stream29/${"a".repeat(247)}")) assertFails(badRepo) { parseGhcrStream29Pkg(badRepo) }
        fun hdrs(vararg kv: Pair<String, String>) = HttpHeaders.of(kv.groupBy({ it.first }, { it.second })) { _, _ -> true }
        fun blob(s: String): Triple<ByteArray, String, Int> = s.encodeToByteArray().let { Triple(it, "sha256:${sha256Hex(it)}", it.size) }
        val (ociIdx, ociMan, dkrList, dkrMan) = listOf("application/vnd.oci.image.index.v1+json", "application/vnd.oci.image.manifest.v1+json", "application/vnd.docker.distribution.manifest.list.v2+json", "application/vnd.docker.distribution.manifest.v2+json")
        val (ociCfg, ociLayer) = "application/vnd.oci.image.config.v1+json" to "application/vnd.oci.image.layer.v1.tar+gzip"
        fun mkImg(cfgJson: String, layerMt: String = ociLayer, sv: String = "2", sz: String = "42", extra: String = "") = blob(cfgJson).let { c ->
            blob("""{"schemaVersion":$sv,"mediaType":"$ociMan",$extra"config":{"mediaType":"$ociCfg","digest":"${c.second}","size":${c.third}},"layers":[{"mediaType":"$layerMt","digest":"sha256:${"a".repeat(64)}","size":$sz}]}""") to c
        }
        val (okMan, okCfg) = mkImg("""{"os":"linux","architecture":"amd64","variant":"v1","history":[{"created_by":"${"x\\\"".repeat(30_000)}"}]}""")
        val tokBody = """{"token":"SECRET_TOK_123"}""".encodeToByteArray()
        fun ok200(mt: String, b: Triple<ByteArray, String, Int>) = Triple(200, hdrs("Content-Type" to mt, "Docker-Content-Digest" to b.second), b.first)
        fun mapSend(vararg routes: Pair<String, Triple<Int, HttpHeaders, ByteArray>>): Pair<MutableList<HttpRequest>, (HttpRequest) -> Triple<Int, HttpHeaders, ByteArray>> {
            val (seen, table) = mutableListOf<HttpRequest>() to routes.toMap()
            return seen to { r ->
                seen.add(r)
                table["${r.uri().host}${r.uri().path}"] ?: error("unexpected ${r.uri()}")
            }
        }
        val base = "ghcr.io/v2/stream29/kodex-cloud"
        val tokRoute = "ghcr.io/token" to Triple(200, hdrs(), tokBody)
        val (seen1, send1) = mapSend(tokRoute, "$base/manifests/${okMan.second}" to ok200("$ociMan; charset=utf-8", okMan), "$base/manifests/0.23.11" to ok200(ociMan, okMan), "$base/blobs/${okCfg.second}" to Triple(200, hdrs("Docker-Content-Digest" to okCfg.second), okCfg.first))
        verifyGhcrAnonymous("kodex-cloud", "0.23.11", okMan.second, send1)
        assertEquals(listOf("scope=repository:stream29/kodex-cloud:pull&service=ghcr.io", "Bearer SECRET_TOK_123"), listOf(seen1[0].uri().rawQuery, seen1[1].headers().firstValue("Authorization").orElse("")))
        assertTrue(seen1[0].headers().allValues("Authorization").isEmpty() && listOf(ociIdx, ociMan, dkrList, dkrMan).all { it in seen1[1].headers().firstValue("Accept").orElse("") } && seen1.all { it.headers().firstValue("Accept-Encoding").orElse("") == "identity" })
        val idx = blob("""{"schemaVersion":2,"mediaType":"$ociIdx","manifests":[{"mediaType":"$ociMan","digest":"${okMan.second}","size":${okMan.third},"platform":{"os":"linux","architecture":"amd64"}},{"mediaType":"$ociMan","digest":"sha256:${"b".repeat(64)}","size":10,"platform":{"os":"linux","architecture":"arm64"}},{"mediaType":"$ociMan","digest":"sha256:${"c".repeat(64)}","size":10,"annotations":{"vnd.docker.reference.type":"attestation-manifest"},"platform":{"os":"unknown","architecture":"unknown"}}]}""")
        val (seen2, send2) = mapSend(tokRoute, "$base/manifests/${idx.second}" to ok200(ociIdx, idx), "$base/manifests/0.23.11" to ok200(ociIdx, idx), "$base/manifests/${okMan.second}" to ok200(ociMan, okMan), "$base/blobs/${okCfg.second}" to Triple(307, hdrs("Location" to "https://pkg-containers.githubusercontent.com/cfg?sig=SECRET_SIG"), byteArrayOf()), "pkg-containers.githubusercontent.com/cfg" to Triple(200, hdrs("Docker-Content-Digest" to okCfg.second), okCfg.first))
        verifyGhcrAnonymous("kodex-cloud", "0.23.11", idx.second, send2)
        assertTrue(seen2.last().headers().allValues("Authorization").isEmpty() && seen2.last().uri().host == "pkg-containers.githubusercontent.com")
        fun assertSafeFail(expCalls: Int, digest: String = okMan.second, expStage: String = "", send: (HttpRequest) -> Triple<Int, HttpHeaders, ByteArray>) {
            val seen = mutableListOf<HttpRequest>()
            val ex = assertFailsWith<IllegalStateException> { verifyGhcrAnonymous("kodex-cloud", "0.23.11", digest) { r ->
                seen.add(r)
                send(r)
            } }
            assertTrue(seen.size == expCalls && ex.cause == null && (expStage.isEmpty() || expStage in ex.message.orEmpty()) && listOf("SECRET_TOK", "SECRET_SIG", "SECRET_BODY", "SECRET_HDR").none { it in ex.message.orEmpty() }, "calls=${seen.size} msg=${ex.message}")
        }
        assertSafeFail(1) { Triple(401, hdrs("X-S" to "SECRET_HDR"), "SECRET_BODY".encodeToByteArray()) }
        for (badTok in listOf("""{"token":""}""", """{"token":"bad token"}""", """{"token":"a","token":"b"}""")) assertSafeFail(1) { Triple(200, hdrs(), badTok.encodeToByteArray()) }
        for (badIdx in listOf(blob("""{"schemaVersion":2,"mediaType":"$ociIdx","manifests":[{"mediaType":"$ociMan","digest":"${okMan.second}","size":${okMan.third},"annotations":{"vnd.docker.reference.type":"attestation-manifest"},"platform":{"os":"linux","architecture":"amd64"}}]}"""), blob("""{"schemaVersion":2,"mediaType":"$ociIdx","manifests":[{"mediaType":"$ociMan","digest":"${okMan.second}","size":${okMan.third},"platform":{"os":"linux","architecture":"amd64"}},{"mediaType":"$ociMan","digest":"sha256:${"b".repeat(64)}","size":"42","platform":{"os":"linux","architecture":"arm64"}}]}"""))) assertSafeFail(3, badIdx.second, "index-select", mapSend(tokRoute, "$base/manifests/${badIdx.second}" to ok200(ociIdx, badIdx), "$base/manifests/0.23.11" to ok200(ociIdx, badIdx)).second)
        val (badPlatMan, badPlatCfg) = mkImg("""{"os":"linux","architecture":"arm64"}""")
        assertSafeFail(4, badPlatMan.second, "config-verify", mapSend(tokRoute, "$base/manifests/${badPlatMan.second}" to ok200(ociMan, badPlatMan), "$base/manifests/0.23.11" to ok200(ociMan, badPlatMan), "$base/blobs/${badPlatCfg.second}" to Triple(200, hdrs(), badPlatCfg.first)).second)
        for (bad in listOf(mkImg("""{"os":"linux","architecture":"amd64"}""", sv = "\"2\"").first, mkImg("""{"os":"linux","architecture":"amd64"}""", sz = "\"42\"").first, mkImg("""{"os":"linux","architecture":"amd64"}""", extra = "\"artifactType\":\"x\",").first, mkImg("""{"os":"linux","architecture":"amd64"}""", layerMt = "application/vnd.in-toto+json").first)) assertSafeFail(3, bad.second, "", mapSend(tokRoute, "$base/manifests/${bad.second}" to ok200(ociMan, bad), "$base/manifests/0.23.11" to ok200(ociMan, bad)).second)
        assertSafeFail(3, okMan.second, "manifest-tag", mapSend(tokRoute, "$base/manifests/${okMan.second}" to ok200(ociMan, okMan), "$base/manifests/0.23.11" to Triple(200, hdrs("Content-Type" to ociMan, "Docker-Content-Digest" to "sha256:${"9".repeat(64)}"), okMan.first)).second)
        assertSafeFail(2, okMan.second, "manifest-digest", mapSend(tokRoute, "$base/manifests/${okMan.second}" to Triple(200, hdrs("Content-Type" to ociMan, "Docker-Content-Digest" to okMan.second), "tampered".encodeToByteArray())).second)
        for (badLoc in listOf("https://evil.example/x?sig=SECRET_SIG", "https://pkg-containers.githubusercontent.com:8443/x?sig=SECRET_SIG", "https://u@pkg-containers.githubusercontent.com/x?sig=SECRET_SIG", "https://pkg-containers.githubusercontent.com/x#f")) assertSafeFail(4, okMan.second, "config-redirect", mapSend(tokRoute, "$base/manifests/${okMan.second}" to ok200(ociMan, okMan), "$base/manifests/0.23.11" to ok200(ociMan, okMan), "$base/blobs/${okCfg.second}" to Triple(307, hdrs("Location" to badLoc), byteArrayOf())).second)
        assertSafeFail(1) { throw RuntimeException("net SECRET_TOK https://pkg-containers.githubusercontent.com/x?sig=SECRET_SIG") }
    }
}
