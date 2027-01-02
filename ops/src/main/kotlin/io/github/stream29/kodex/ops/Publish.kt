package io.github.stream29.kodex.ops
import com.github.luben.zstd.ZstdInputStream
import kotlinx.serialization.json.*
import java.io.*
import java.net.URI
import java.net.http.*
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.*
private val json = Json { isLenient = false }
private val cliTargets = listOf("linux-x64", "linux-arm64", "macos-arm64", "windows-x64")
private val ossMimes = mapOf("wasm" to "application/wasm", "js" to "text/javascript; charset=utf-8", "mjs" to "text/javascript; charset=utf-8", "ttf" to "font/ttf", "woff2" to "font/woff2", "woff" to "font/woff", "otf" to "font/otf")
private val ossExcluded = setOf("index.html", "asset-manifest.json", "version.txt", "sw.js", "browser-auth.js")
private val archTokens = mapOf("linux-x64" to ("ELF 64-bit" to listOf("x86-64", "x86_64")), "linux-arm64" to ("ELF 64-bit" to listOf("aarch64")), "macos-arm64" to ("Mach-O 64-bit" to listOf("arm64")), "windows-x64" to ("PE32+" to listOf("x86-64", "x86_64")))
internal val proxyVars: Array<String> = arrayOf("HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY", "http_proxy", "https_proxy", "no_proxy")
private val errBlockTokens = listOf("unauthorized", "denied", "forbidden", "oauth", "token", "timeout", "timed out", "connection", "rate limit", "too many requests", "context", "builder", "daemon", "socket", "no such host", "tls", "x509", "config", "executable", "command not found", "401", "403", "429", "500", "502", "503", "504")
internal fun isNotFoundOutput(text: String): Boolean = text.lowercase().let { s -> listOf("not found", "nosuchkey", "http 404", "statuscode=404").any { it in s } && errBlockTokens.none { it in s } }
internal fun isGhcrTagAbsent(text: String, ref: String): Boolean = ref.lowercase().let { r ->
    text.lowercase().let { s -> r.startsWith("ghcr.io/") && errBlockTokens.none { it in s } && Regex("""(?:^|[^a-z0-9._:@/-])${Regex.escape(r)}:\s*(?:not found|manifest[_ ]unknown|name[_ ]unknown)(?:\s|$|[.,;\)])""").containsMatchIn(s) }
}
internal fun verifyOssHeaders(stat: String, contentType: String, contentEncoding: String?): Boolean {
    val pairs = if (stat.trimStart().startsWith("{")) parseObj(stat.encodeToByteArray()).entries.map { (k, v) -> k.lowercase().replace("-", "") to (v as? JsonPrimitive)?.contentOrNull.orEmpty().trim().lowercase() }
    else stat.lines().mapNotNull { l -> l.indexOf(':').takeIf { it > 0 }?.let { l.substring(0, it).trim().lowercase().replace("-", "") to l.substring(it + 1).trim().lowercase() } }
    if (pairs.groupingBy { it.first }.eachCount().any { it.value > 1 }) return false
    val map = pairs.toMap()
    return "immutable" in map["cachecontrol"].orEmpty().split(',').map(String::trim).toSet() && map["contenttype"] == contentType.trim().lowercase() && map["contentencoding"]?.ifEmpty { null } == contentEncoding?.trim()?.lowercase()
}
internal fun activeRsSelector(depObj: JsonObject, rsListObj: JsonObject, dep: String): String {
    val meta = depObj.getValue("metadata").jsonObject
    val (duid, rev) = meta.str("uid") to meta.getValue("annotations").jsonObject.str("deployment.kubernetes.io/revision")
    val rs = rsListObj.getValue("items").jsonArray.map { it.jsonObject }.single { r -> r.getValue("metadata").jsonObject.let { rm -> rm["annotations"]?.jsonObject?.get("deployment.kubernetes.io/revision")?.jsonPrimitive?.content == rev && rm["ownerReferences"]?.jsonArray.orEmpty().any { it.jsonObject["uid"]?.jsonPrimitive?.content == duid } } }
    return "app.kubernetes.io/name=$dep,pod-template-hash=${rs.getValue("metadata").jsonObject.getValue("labels").jsonObject.str("pod-template-hash")}"
}
internal fun isPodReadyWithUid(podListObj: JsonObject, uid: String): Boolean = podListObj.getValue("items").jsonArray.single().jsonObject.let { p -> p.getValue("metadata").jsonObject.str("uid") == uid && p.getValue("status").jsonObject["conditions"]?.jsonArray.orEmpty().any { it.jsonObject["type"]?.jsonPrimitive?.content == "Ready" && it.jsonObject["status"]?.jsonPrimitive?.content == "True" } }
internal fun parseOpts(args: List<String>): Map<String, List<String>> = buildMap<String, MutableList<String>> {
    var i = 0
    while (i < args.size) args[i++].let { a ->
        if (a.startsWith("--")) getOrPut(a.removePrefix("--")) { mutableListOf() }.add(if (i < args.size && !args[i].startsWith("--")) args[i++] else "true")
        else getOrPut("_pos") { mutableListOf() }.add(a)
    }
}
internal fun Map<String, List<String>>.req(key: String): String = this[key]?.singleOrNull()?.takeIf(String::isNotBlank) ?: error("Missing/duplicate --$key")
internal fun Map<String, List<String>>.opt(key: String): String? = this[key]?.singleOrNull()?.takeIf(String::isNotBlank)
internal fun requireSafeIdent(value: String, label: String): String = value.also { require(Regex("^[A-Za-z_][A-Za-z0-9_]*$").matches(it)) { "Unsafe identifier for $label: $it" } }
private fun requireVer(v: String): String = v.also { require(Regex("^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$").matches(it)) { "Invalid version: $it" } }
internal fun isOssWebAsset(path: String, policy: String = ""): Boolean = path.substringAfterLast('.', "") in ossMimes && policy != "entry" && path !in ossExcluded && !path.startsWith("icons/") && "sqlite" !in path
internal fun mimeFor(path: String): String = ossMimes[path.substringAfterLast('.', "")] ?: error("Unsupported MIME: $path")
internal fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
internal fun sha256File(path: Path): String = sha256Hex(Files.readAllBytes(path))
internal fun gzipBytes(raw: ByteArray): ByteArray = ByteArrayOutputStream().apply { GZIPOutputStream(this).use { it.write(raw) } }.toByteArray()
internal fun gunzipBytes(gz: ByteArray): ByteArray = GZIPInputStream(ByteArrayInputStream(gz)).use { it.readBytes() }
internal fun zstdDecompress(zst: ByteArray): ByteArray = ZstdInputStream(ByteArrayInputStream(zst)).use { it.readBytes() }
internal fun mergeAccountLine(raw: String, line: String, id: String, field: Int): ByteArray {
    val (lines, name) = raw.lines().filter(String::isNotEmpty) to line.substringBefore(':')
    val exact = lines.count { it == line }
    require(exact <= 1 && lines.none { it != line && (it.substringBefore(':') == name || it.split(':').getOrNull(field) == id) }) { "Account conflict for $name/$id" }
    return ((if (exact == 1) lines else lines + line).joinToString("\n") + "\n").encodeToByteArray()
}
internal fun JsonObject.str(k: String): String = getValue(k).jsonPrimitive.content
internal fun JsonObject.num(k: String): Long = getValue(k).jsonPrimitive.long
internal fun parseObj(raw: ByteArray): JsonObject = json.parseToJsonElement(raw.decodeToString()).jsonObject
private fun repoRoot(): Path = if (Files.isRegularFile(Path.of("version.txt"))) Path.of(".") else Path.of("..")
private fun withTempDir(prefix: String, block: (Path) -> Unit) = Files.createTempDirectory(prefix, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))).let { dir ->
    try { block(dir) } finally { dir.toFile().deleteRecursively() }
}
private fun ZipFile.readEntry(name: String): ByteArray = getInputStream(requireNotNull(getEntry(name)) { "Missing JAR entry: $name" }).use { it.readBytes() }
private fun ZipFile.readWebEntry(path: String): ByteArray = (getEntry("static/web/$path") to getEntry("static/web/$path.gz")).let { (raw, gz) ->
    require((raw != null) xor (gz != null)) { "Expected exactly one of static/web/$path(.gz)" }
    if (raw != null) getInputStream(raw).use { it.readBytes() } else gunzipBytes(getInputStream(gz).use { it.readBytes() })
}
private fun cliBinName(v: String, target: String): String = "kodex-$v-$target${if (target == "windows-x64") ".exe" else ""}"
internal fun verifyRelease(opts: Map<String, List<String>>) {
    val (jar, expectedV) = Path.of(opts.req("jar")) to requireVer(opts.opt("version") ?: Files.readString(repoRoot().resolve("version.txt")).trim())
    ZipFile(jar.toFile()).use { zip ->
        check(zip.readEntry("kodex-cloud-version.txt").decodeToString().trim() == expectedV) { "JAR version mismatch" }
        val cliEntries = zip.entries().asSequence().map { it.name }.filter { it.startsWith("static/cli/") && !it.endsWith("/") }.toSet()
        check(cliEntries == setOf("static/cli/manifest.json", "static/cli/kodex-$expectedV-SHA256SUMS.txt") + cliTargets.map { "static/cli/${cliBinName(expectedV, it)}.zst" }) { "static/cli/ mismatch: $cliEntries" }
        val cliMan = parseObj(zip.readEntry("static/cli/manifest.json"))
        check(cliMan.num("schema_version") == 2L && cliMan.str("version") == expectedV && cliMan.str("business_protocol") == expectedV && (cliMan["static_base_url"] == null || cliMan["static_base_url"] is JsonNull)) { "CLI manifest v2 header mismatch" }
        val sums = zip.readEntry("static/cli/kodex-$expectedV-SHA256SUMS.txt").decodeToString().trim().lines().associate { it.substringAfter("  ") to it.substringBefore("  ") }
        val targetsObj = cliMan.getValue("targets").jsonObject
        check(sums.size == cliTargets.size && targetsObj.keys == cliTargets.toSet()) { "CLI target count mismatch" }
        withTempDir("kodex-verify-") { tmp ->
            for (t in cliTargets) {
                val bin = cliBinName(expectedV, t)
                val zst = zip.readEntry("static/cli/$bin.zst")
                val (raw, meta) = zstdDecompress(zst) to targetsObj.getValue(t).jsonObject
                check(sums["$bin.zst"] == sha256Hex(zst) && meta.str("path") == "/downloads/cli/$bin" && meta.num("size") == raw.size.toLong() && meta.str("sha256") == sha256Hex(raw) && meta["gzip_available"]?.jsonPrimitive?.boolean == true) { "CLI artifact mismatch: $t" }
                val f = tmp.resolve(bin).also { Files.write(it, raw) }
                val (desc, expectedArch) = exec(listOf("file", "-b", "$f"), 30).second to archTokens.getValue(t)
                check(expectedArch.first in desc && expectedArch.second.any { it in desc }) { "Unexpected binary arch for $t: $desc" }
                if (t == "macos-arm64" && System.getProperty("os.name").lowercase().contains("mac")) exec(listOf("codesign", "--verify", "--strict", "--verbose=2", "$f"), 30)
            }
        }
        val webMan = parseObj(zip.readWebEntry("asset-manifest.json"))
        val model = webMan.getValue("model").jsonObject
        check(Regex("^[0-9a-f]{64}$").matches(webMan.str("release")) && model.num("schema") == 1L && model.str("protocol") == expectedV && sha256Hex(zip.readWebEntry("index.html")) == webMan.str("indexSha256")) { "Web asset-manifest header mismatch" }
        if (zip.getEntry("static/web/version.txt") != null || zip.getEntry("static/web/version.txt.gz") != null) check(zip.readWebEntry("version.txt").decodeToString().trim() == expectedV) { "Web version.txt mismatch" }
        for (a in model.getValue("assets").jsonArray.map { it.jsonObject }) zip.readWebEntry(a.str("path")).let { raw -> check(raw.size.toLong() == a.num("bytes") && sha256Hex(raw) == a.str("sha256")) { "Web asset digest mismatch: ${a["path"]}" } }
        println("Verified $jar v$expectedV webRelease=${webMan.str("release")}")
    }
}
internal fun publishImage(opts: Map<String, List<String>>) {
    val (role, v) = opts.req("role").also { require(it in setOf("cloud", "admin", "probe")) { "Invalid role: $it" } } to requireVer(opts.req("version"))
    val (jar, dockerfile) = Path.of(opts.req("jar")) to Path.of(opts.opt("dockerfile") ?: repoRoot().resolve("deploy/docker/Dockerfile.jvm").toString())
    val (base, repo) = opts.req("base-image").also { require("@sha256:" in it) { "Base image must pin @sha256 digest" } } to opts.req("repo").also { require(it.startsWith("ghcr.io/stream29/")) { "Unexpected GHCR repo: $it" } }
    if (role != "probe") ZipFile(jar.toFile()).use { check(it.readEntry("kodex-$role-version.txt").decodeToString().trim() == v) { "$role JAR version != $v" } }
    withTempDir("kodex-img-") { tmp ->
        val anonDir = Files.createDirectory(tmp.resolve("anon-docker")).toString()
        val anonEnv = cleanEnv(*proxyVars, extra = mapOf("HOME" to anonDir, "DOCKER_CONFIG" to anonDir))
        val dockerEnv = cleanEnv("DOCKER_CONFIG", "DOCKER_HOST", "DOCKER_CONTEXT", "DOCKER_TLS_VERIFY", "DOCKER_CERT_PATH", *proxyVars)
        val ref = "$repo:$v"
        val (preRc, preOut, preErr) = exec(listOf("docker", "buildx", "imagetools", "inspect", ref), 60, env = dockerEnv, checkExit = false)
        check(preRc != 0 && isGhcrTagAbsent("$preOut\n$preErr", ref)) { if (preRc == 0) "GHCR tag already exists: $ref" else "Uncertain GHCR inspect for $ref (rc=$preRc): ${preErr.ifBlank { preOut }}" }
        val ctx = Files.createDirectory(tmp.resolve("ctx"))
        val cid = exec(listOf("docker", "create", "--platform", "linux/amd64", base), 120, env = dockerEnv).second.trim()
        try { for (f in listOf("passwd", "group")) exec(listOf("docker", "cp", "$cid:/etc/$f", "${tmp.resolve("$f.base")}"), 60, env = dockerEnv) } finally { runCatching { exec(listOf("docker", "rm", "-f", cid), 60, env = dockerEnv, checkExit = false) } }
        Files.write(ctx.resolve("passwd"), mergeAccountLine(Files.readString(tmp.resolve("passwd.base")), "kodex:x:10001:10001:Kodex:/var/lib/kodex:/usr/sbin/nologin", "10001", 2))
        Files.write(ctx.resolve("group"), mergeAccountLine(Files.readString(tmp.resolve("group.base")), "kodex:x:10001:", "10001", 2))
        for ((src, name) in listOf(dockerfile to "Dockerfile.jvm", jar to "app.jar")) Files.copy(src, ctx.resolve(name))
        exec(listOf("docker", "buildx", "build", "--platform", "linux/amd64", "-f", "${ctx.resolve("Dockerfile.jvm")}", "--build-arg", "JAVA_IMAGE=$base", "-t", "$repo:$v", "--push", "--metadata-file", "${tmp.resolve("meta.json")}", "$ctx"), 600, env = dockerEnv)
        val digest = parseObj(Files.readAllBytes(tmp.resolve("meta.json"))).str("containerimage.digest").also { check(Regex("^sha256:[0-9a-f]{64}$").matches(it)) { "Invalid digest: $it" } }
        val (inspected, tagOut) = exec(listOf("docker", "buildx", "imagetools", "inspect", "$repo@$digest"), 120, env = anonEnv).second to exec(listOf("docker", "buildx", "imagetools", "inspect", "$repo:$v"), 120, env = anonEnv).second
        check("linux/amd64" in inspected && digest in inspected && digest in tagOut) { "Anonymous GHCR readback failed for $repo:$v@$digest" }
        println("$repo@$digest")
    }
}
internal fun publishGithub(opts: Map<String, List<String>>) {
    val (v, sha, repo) = Triple(requireVer(opts.req("version")), opts.req("commit").also { require(Regex("^[0-9a-f]{40}$").matches(it)) { "Expected 40-hex commit SHA: $it" } }, opts.opt("repo") ?: "Stream29/Kodex")
    val ghEnv = cleanEnv("GH_TOKEN", "GITHUB_TOKEN", "GH_CONFIG_DIR", "GH_HOST", "XDG_CONFIG_HOME", *proxyVars)
    val (jar, sums) = Path.of(opts.req("jar")) to Path.of(opts.req("sums"))
    val (jarSha, sumsSha) = (sha256File(jar) to sha256File(sums)).also { check(Files.readString(sums).trim() == "${it.first}  ${jar.fileName}") { "Outer SHA256SUMS mismatch" } }
    fun resolveTagCommit(): String? {
        val (rc, out, err) = exec(listOf("gh", "api", "repos/$repo/git/ref/tags/v$v"), 60, env = ghEnv, checkExit = false)
        if (rc != 0) return if (isNotFoundOutput("$out\n$err")) null else error("Uncertain GitHub tag lookup v$v (rc=$rc): ${err.ifBlank { out }}")
        val obj = parseObj(out.encodeToByteArray()).getValue("object").jsonObject
        return if (obj.str("type") == "commit") obj.str("sha") else parseObj(exec(listOf("gh", "api", "repos/$repo/git/tags/${obj.str("sha")}"), 60, env = ghEnv).second.encodeToByteArray()).getValue("object").jsonObject.also { check(obj.str("type") == "tag" && it.str("type") == "commit") { "Unexpected tag object: $obj" } }.str("sha")
    }
    resolveTagCommit()?.let { check(it == sha) { "Remote tag v$v already points to $it != $sha" } }
    exec(listOf("gh", "release", "create", "v$v", "--repo", repo, "--target", sha, "--title", "v$v", "--notes-file", opts.req("notes-file"), "--notes-start-tag", opts.req("prev-tag"), "$jar", "$sums"), 300, env = ghEnv)
    check(resolveTagCommit() == sha) { "Remote tag refs/tags/v$v commit SHA mismatch" }
    withTempDir("kodex-gh-") { dl ->
        exec(listOf("gh", "release", "download", "v$v", "--repo", repo, "--dir", "$dl"), 300, env = ghEnv)
        check(sha256File(dl.resolve(jar.fileName)) == jarSha && sha256File(dl.resolve(sums.fileName)) == sumsSha) { "GitHub release readback digest mismatch" }
    }
    println("Published GitHub release v$v ($repo@$sha)")
}
internal fun publishOss(opts: Map<String, List<String>>) {
    val (v, bucket) = requireVer(opts.req("version")) to opts.req("bucket")
    val ossBase = listOf("ossutil", "-c", opts.req("config"), "-e", opts.opt("endpoint") ?: "oss-cn-shanghai.aliyuncs.com")
    val ossEnv = cleanEnv("OSS_ACCESS_KEY_ID", "OSS_ACCESS_KEY_SECRET", "OSS_SESSION_TOKEN", "OSS_ENDPOINT", "OSS_REGION", *proxyVars)
    withTempDir("kodex-oss-") { tmp ->
        fun uploadImmutable(key: String, wire: ByteArray, rawSha: String, contentType: String, contentEncoding: String?) {
            val (bk, dl) = listOf("--bucket", bucket, "--key", key) to tmp.resolve(sha256Hex(key.encodeToByteArray()) + ".dl")
            fun verifyReadback(stat: String) {
                check(verifyOssHeaders(stat, contentType, contentEncoding)) { "OSS metadata mismatch for $key: $stat" }
                exec(ossBase + listOf("api", "get-object") + bk + listOf("$dl"), 120, env = ossEnv)
                Files.readAllBytes(dl).let { bytes -> check(sha256Hex(bytes) == sha256Hex(wire) && sha256Hex(gunzipBytes(bytes)) == rawSha) { "OSS readback mismatch: $key" } }
            }
            val (stCode, stOut, stErr) = exec(ossBase + listOf("api", "head-object") + bk, 60, env = ossEnv, checkExit = false)
            if (stCode == 0) return verifyReadback(stOut)
            check(isNotFoundOutput("$stOut\n$stErr")) { "Uncertain OSS head-object for $key (rc=$stCode): ${stErr.ifBlank { stOut }}" }
            val src = tmp.resolve(sha256Hex(key.encodeToByteArray()) + ".up").also { Files.write(it, wire) }
            exec(ossBase + listOf("api", "put-object") + bk + listOf("--body", "$src", "--cache-control", "public,max-age=31536000,immutable", "--content-type", contentType, "--forbid-overwrite") + contentEncoding?.let { listOf("--content-encoding", it) }.orEmpty(), 180, env = ossEnv)
            verifyReadback(exec(ossBase + listOf("api", "head-object") + bk, 60, env = ossEnv).second)
        }
        ZipFile(Path.of(opts.req("jar")).toFile()).use { zip ->
            check(zip.readEntry("kodex-cloud-version.txt").decodeToString().trim() == v) { "JAR version != $v" }
            val webMan = parseObj(zip.readWebEntry("asset-manifest.json"))
            for (a in webMan.getValue("model").jsonObject.getValue("assets").jsonArray.map { it.jsonObject }) {
                val path = a.str("path")
                if (!isOssWebAsset(path, a["policy"]?.jsonPrimitive?.content.orEmpty())) continue
                val raw = zip.readWebEntry(path)
                val sha = a.str("sha256").also { check(it == sha256Hex(raw)) { "Web SHA mismatch: $path" } }
                uploadImmutable("web/$sha/$path", gzipBytes(raw), sha, mimeFor(path), "gzip")
            }
            val cliTargetsObj = parseObj(zip.readEntry("static/cli/manifest.json")).getValue("targets").jsonObject
            for (t in cliTargets) {
                val bin = cliBinName(v, t)
                val raw = zstdDecompress(zip.readEntry("static/cli/$bin.zst"))
                val rawSha = cliTargetsObj.getValue(t).jsonObject.str("sha256").also { check(it == sha256Hex(raw)) { "CLI SHA mismatch: $bin" } }
                uploadImmutable("cli/$v/$bin.gz", gzipBytes(raw), rawSha, "application/gzip", null)
            }
            opts.opt("public-base-url")?.let { base -> HttpClient.newHttpClient().use { hc -> check(hc.send(HttpRequest.newBuilder(URI.create("${base.trimEnd('/')}/asset-manifest.json")).GET().build(), HttpResponse.BodyHandlers.ofString()).let { it.statusCode() == 200 && parseObj(it.body().encodeToByteArray())["release"] == webMan["release"] }) { "Public manifest release mismatch" } } }
        }
    }
}
