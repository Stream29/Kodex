package io.github.stream29.kodex.ops
import kotlinx.serialization.json.*
import java.io.*
import java.net.http.*
import java.nio.file.*
import java.util.*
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
private val jsonTokRe = Regex("""-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?|true|false|null|[\[\]{}:,]""")
private val jsonEscRe = Regex("""\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4})""")
private val ossAuxRe = mapOf("Request Id" to Regex("""^(?=.*[0-9])[A-Za-z0-9._-]+\.?$"""), "EC" to Regex("""^(?:[0-9]{4}-[0-9]{8}|(?=.*[0-9])[A-Za-z0-9-]+)\.?$"""), "Request Endpoint" to Regex("""^(?:HEAD )?(?:https?://)?[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+(?::[0-9]+)?(?:/(?!\.\.(?:/|\.|$))(?:[A-Za-z0-9._~-]|%[0-9A-Fa-f]{2})+)*/?\.?$"""),
    "Timestamp" to Regex("""^(?:\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z| [+-]00:?00 UTC|[+-]\d{2}:?\d{2})?|[A-Z][a-z]{2}, \d{2} [A-Z][a-z]{2} \d{4} \d{2}:\d{2}:\d{2} GMT)\.?$"""))
private fun String.splitLines(): List<String> = replace("\r\n", "\n").split('\n').map { it.trimEnd(' ', '\t') }
private fun String.splitTrim(c: Char): List<String> = split(c).map { it.trim(' ', '\t').lowercase() }
private fun stripElapsed(raw: String): String = raw.splitLines().dropLastWhile(String::isEmpty).let { if (it.lastOrNull()?.matches(Regex("""^\d+(?:\.\d+)?\(s\) elapsed$""")) == true) it.dropLast(1) else it }.joinToString("\n")
internal fun isOssHeadMissing(out: String, err: String): Boolean = err.splitLines().dropWhile(String::isEmpty).dropLastWhile(String::isEmpty).let { ls ->
    if (!stripElapsed(out).splitLines().all(String::isEmpty) || ls.size < 3 || ls[1] != "Http Status Code: 404." || ls[2] !in setOf("Error Code: NoSuchKey.", "Error Code: NotFound.")) return false
    if (!Regex("""^(?:Error:[ \t]+)?operation error (?:(?:OSS|oss):[ \t]+)?HeadObject[,:][ \t]+Error returned by Service\.$""").matches(ls[0])) return false
    mutableSetOf<String>().let { seen -> ls.drop(3).all { l -> l.indexOf(':').takeIf { it > 0 }?.let { l.substring(0, it) to l.substring(it + 1) }?.let { (k, r) ->
        seen.add(k) && '\r' !in r && (r.isEmpty() || r.startsWith(' ')) && r.drop(1).let { v -> if (k == "Message") v.trimEnd('.', ' ', '\t').lowercase() in setOf("", "the specified key does not exist", "not found", "notfound", "no such key", "nosuchkey") else ossAuxRe[k]?.matches(v) == true } } == true } } }
private fun checkStrictJson(s: String): Boolean {
    var pos = 0
    fun next(): String? {
        while (pos < s.length && s[pos] in " \t\r\n") pos++
        if (pos >= s.length) return null
        if (s[pos] != '"') return jsonTokRe.matchAt(s, pos)?.also { pos = it.range.last + 1 }?.value
        var i = pos + 1
        while (i < s.length && s[i] != '"') i = if (s[i] == '\\') jsonEscRe.matchAt(s, i)?.range?.last?.plus(1) ?: return null else if (s[i].code >= 0x20) i + 1 else return null
        return if (i < s.length) s.substring(pos, i + 1).also { pos = i + 1 } else null
    }
    fun read(t: String? = next()): Boolean {
        if (t != "{" && t != "[") return t != null && t !in setOf(":", ",", "}", "]")
        val (end, keys) = (if (t == "{") "}" else "]") to mutableSetOf<String>()
        var cur = next() ?: return false
        while (cur != end) {
            if (if (t == "{") !cur.startsWith('"') || !keys.add(json.parseToJsonElement(cur).jsonPrimitive.content) || next() != ":" || !read() else !read(cur)) return false
            cur = next().let { if (it == end) end else if (it == ",") next()?.takeIf { n -> n != end } ?: return false else return false }
        }
        return true
    }
    return next() == "{" && read("{") && s.substring(pos).all { it in " \t\r\n" }
}
internal fun parseOssHead(stat: String, type: String, enc: String?, legacyJs: Boolean = false): Pair<Long, String?>? {
    val (hdr, map) = (stripElapsed(stat).takeIf(::checkStrictJson)?.let { json.parseToJsonElement(it).jsonObject["Header"] as? JsonObject } ?: return null) to mutableMapOf<String, String>()
    for ((rawK, rawV) in hdr) rawK.lowercase().takeIf { it in setOf("cache-control", "content-type", "content-encoding", "content-length", "content-md5") }?.let { k ->
        val v = ((rawV as? JsonArray)?.singleOrNull() as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.trim(' ', '\t')?.takeIf(String::isNotEmpty) ?: return null
        if (map.put(k, v) != null) return null }
    val (ct, len) = (map["content-type"] ?: return null) to (map["content-length"]?.takeIf { Regex("^[0-9]+$").matches(it) }?.toLongOrNull() ?: return null)
    val ctOk = if (type == "text/javascript; charset=utf-8") ct.splitTrim(';').let { p -> (p.size == 2 && p[0] == "text/javascript" && p[1].splitTrim('=') == listOf("charset", "utf-8")) || (legacyJs && p == listOf("text/javascript")) } else ct.lowercase() == type.lowercase()
    return if (map["cache-control"]?.splitTrim(',') == listOf("public", "max-age=31536000", "immutable") && map["content-encoding"]?.lowercase() == enc?.lowercase() && ctOk) len to map["content-md5"] else null
}
internal fun encodeOssKey(key: String): String = HexFormat.of().withUpperCase().let { hex -> key.split('/').joinToString("/") { s -> s.encodeToByteArray().joinToString("") { b -> (b.toInt() and 0xFF).toChar().let { c -> if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "-._~") "$c" else "%${hex.toHexDigits(b)}" } } } }
internal fun gunzipOssBytes(gz: ByteArray): ByteArray = ByteArrayInputStream(gz.also { require(it.size >= 18 && (it[3].toInt() and 0xE0) == 0) { "Invalid gzip header" } }).let { bais -> object : GZIPInputStream(bais) {
    val rem = bais.available().toLong()
    fun readStrict(): ByteArray = readBytes().also { require(inf.bytesRead + 8L == rem) { "Trailing or multi-member gzip" } }
}.use { it.readStrict() } }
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
internal fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes))
internal fun sha256File(path: Path): String = sha256Hex(Files.readAllBytes(path))
internal fun gzipBytes(raw: ByteArray): ByteArray = ByteArrayOutputStream().apply { GZIPOutputStream(this).use { it.write(raw) } }.toByteArray()
internal fun gunzipBytes(gz: ByteArray): ByteArray = GZIPInputStream(ByteArrayInputStream(gz)).use { it.readBytes() }
internal fun zstdDecompress(zst: ByteArray): ByteArray = com.github.luben.zstd.ZstdInputStream(ByteArrayInputStream(zst)).use { it.readBytes() }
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
private fun withTempDir(prefix: String, block: (Path) -> Unit) = Files.createTempDirectory(prefix, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))).toAbsolutePath().normalize().let { dir ->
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
    val (base, repo) = opts.req("base-image").also { require("@sha256:" in it) { "Base image must pin @sha256 digest" } } to opts.req("repo").also(::parseGhcrStream29Pkg)
    if (role != "probe") ZipFile(jar.toFile()).use { check(it.readEntry("kodex-$role-version.txt").decodeToString().trim() == v) { "$role JAR version != $v" } }
    withTempDir("kodex-img-") { tmp ->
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
        println("Pushed (pending anonymous readback): $ref $repo@$digest")
        verifyGhcrAnonymousLive(parseGhcrStream29Pkg(repo), v, digest)
        println("$repo@$digest")
    }
}
internal fun parseGhcrStream29Pkg(repo: String): String = repo.removePrefix("ghcr.io/stream29/").also { p -> require(repo.startsWith("ghcr.io/stream29/") && p.isNotEmpty() && "stream29/$p".length <= 255 && p.split('/').all { Regex("^[a-z0-9]+(?:(?:[._]|__|[-]+)[a-z0-9]+)*$").matches(it) }) { "Invalid GHCR repo: $repo" } }
private fun verifyGhcrAnonymousLive(pkg: String, version: String, digest: String) {
    val coord = "ghcr.io/stream29/$pkg:$version@$digest"
    val client = try { HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).followRedirects(HttpClient.Redirect.NEVER).sslContext(javax.net.ssl.SSLContext.getInstance("TLS").apply { init(emptyArray(), null, null) }).connectTimeout(java.time.Duration.ofSeconds(10)).build() } catch (_: Throwable) { throw IllegalStateException("GHCR anonymous client failed for $coord") }
    var err: Throwable? = null
    try { verifyGhcrAnonymous(pkg, version, digest) { req ->
        val fut = client.sendAsync(req, HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), 4_194_304L))
        try { fut.get(30L, java.util.concurrent.TimeUnit.SECONDS).let { Triple(it.statusCode(), it.headers(), it.body()) } } catch (e: Throwable) {
            fut.cancel(true)
            if (e is InterruptedException) Thread.currentThread().interrupt()
            throw e
        }
    } } catch (e: Throwable) { err = e } finally { try { client.shutdownNow() } catch (_: Throwable) { if (err == null) err = IllegalStateException("GHCR anonymous client-close failed for $coord") } }
    err?.let { throw it }
}
internal fun verifyGhcrAnonymous(pkg: String, version: String, digest: String, send: (HttpRequest) -> Triple<Int, HttpHeaders, ByteArray>) {
    val (digestRe, imgTypes) = Regex("^sha256:[0-9a-f]{64}$") to setOf("application/vnd.oci.image.manifest.v1+json", "application/vnd.docker.distribution.manifest.v2+json")
    val allTypes = setOf("application/vnd.oci.image.index.v1+json", "application/vnd.docker.distribution.manifest.list.v2+json") + imgTypes
    val coord = "ghcr.io/stream29/${parseGhcrStream29Pkg("ghcr.io/stream29/$pkg")}:${requireVer(version)}@$digest".also { require(digestRe.matches(digest)) { "Invalid digest: $digest" } }
    var state: Pair<String, Int?> = "token" to null
    fun hdr(h: HttpHeaders, k: String): String? = h.allValues(k).singleOrNull()?.trim(' ', '\t')?.takeIf(String::isNotEmpty)
    fun str(o: JsonObject, k: String): String? = (o[k] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
    fun linuxAmd64(o: JsonObject): Boolean = str(o, "os") == "linux" && str(o, "architecture") == "amd64" && (o["variant"] == null || o["variant"] is JsonNull || str(o, "variant") in setOf("", "v1")) &&
        (o["os.version"] == null || o["os.version"] is JsonNull || str(o, "os.version") == "") && listOf("os.features", "features").all { k -> o[k]?.takeIf { it !is JsonNull }?.let { (it as? JsonArray)?.isEmpty() == true } ?: true }
    fun strictJson(b: ByteArray): JsonObject = b.decodeToString(throwOnInvalidSequence = true).takeIf(::checkStrictJson)?.let { json.parseToJsonElement(it).jsonObject } ?: error("json")
    fun strictSize(e: JsonElement?): Long = (e as? JsonPrimitive)?.takeIf { !it.isString && Regex("^(0|[1-9][0-9]*)$").matches(it.content) }?.content?.toLong() ?: error("size")
    fun strictDigest(e: JsonElement?): String = (e as? JsonPrimitive)?.takeIf { it.isString && digestRe.matches(it.content) }?.content ?: error("digest")
    fun get(stName: String, uri: java.net.URI, vararg extra: Pair<String, String>): Triple<Int, HttpHeaders, ByteArray> {
        state = stName to null
        return send(HttpRequest.newBuilder(uri).header("Accept-Encoding", "identity").apply { extra.forEach { (k, v) -> header(k, v) } }.GET().build()).also { state = stName to it.first }
    }
    try {
        val token = get("token", java.net.URI("https://ghcr.io/token?scope=repository:stream29/$pkg:pull&service=ghcr.io")).let { (st, _, b) -> requireNotNull(if (st == 200) str(strictJson(b), "token")?.takeIf { Regex("^[A-Za-z0-9._~+/-]+=*$").matches(it) } else null) }
        fun fetchManifest(stName: String, ref: String, expDigest: String, expSize: Long? = null, expType: String? = null): Pair<String, ByteArray> {
            val (st, h, body) = get(stName, java.net.URI("https://ghcr.io/v2/stream29/$pkg/manifests/$ref"), "Authorization" to "Bearer $token", "Accept" to allTypes.joinToString(", "))
            return requireNotNull(hdr(h, "Content-Type")?.substringBefore(';')?.trim(' ', '\t')?.lowercase()?.takeIf { st == 200 && it in allTypes && (expType == null || it == expType) && hdr(h, "Docker-Content-Digest") == expDigest && "sha256:${sha256Hex(body)}" == expDigest && (expSize == null || body.size.toLong() == expSize) }) to body
        }
        fun parseManifest(stName: String, body: ByteArray, ct: String): JsonObject {
            state = stName to 200
            return strictJson(body).also { obj -> require("artifactType" !in obj && "subject" !in obj && (obj["schemaVersion"] as? JsonPrimitive)?.let { !it.isString && it.content == "2" } == true && (obj["mediaType"] == null || str(obj, "mediaType")?.lowercase() == ct)) }
        }
        val (topCt, topBody) = fetchManifest("manifest-digest", digest, digest)
        val topObj = fetchManifest("manifest-tag", version, digest, expType = topCt).let { parseManifest("manifest-parse", topBody, topCt) }
        val imageObj = if (topCt in imgTypes) topObj else {
            state = "index-select" to null
            val d = (topObj["manifests"] as JsonArray).map { it.jsonObject.also { m -> strictSize(m["size"]) } }.single { m -> str(m, "mediaType")?.lowercase() in imgTypes && "artifactType" !in m && (m["annotations"] as? JsonObject)?.let { str(it, "vnd.docker.reference.type") } != "attestation-manifest" && (m["platform"] as? JsonObject)?.let(::linuxAmd64) == true }
            val (cCt, cBody) = strictDigest(d["digest"]).let { cd -> fetchManifest("manifest-child", cd, cd, strictSize(d["size"]), requireNotNull(str(d, "mediaType")).lowercase()) }
            parseManifest("manifest-child-parse", cBody, cCt)
        }
        state = "image-manifest" to null
        (imageObj["layers"] as JsonArray).map { it.jsonObject }.let { ls -> require(ls.isNotEmpty() && ls.all { l -> strictDigest(l["digest"]).isNotEmpty() && strictSize(l["size"]) >= 0L && str(l, "mediaType")?.lowercase() in setOf("application/vnd.oci.image.layer.v1.tar", "application/vnd.oci.image.layer.v1.tar+gzip", "application/vnd.oci.image.layer.v1.tar+zstd", "application/vnd.docker.image.rootfs.diff.tar", "application/vnd.docker.image.rootfs.diff.tar.gzip") }) }
        val (cfgDigest, cfgSize) = (imageObj["config"] as JsonObject).also { require(str(it, "mediaType")?.lowercase() in setOf("application/vnd.oci.image.config.v1+json", "application/vnd.docker.container.image.v1+json")) }.let { strictDigest(it["digest"]) to strictSize(it["size"]) }
        val (bSt, bHdrs, bBody) = get("config-blob", java.net.URI("https://ghcr.io/v2/stream29/$pkg/blobs/$cfgDigest"), "Authorization" to "Bearer $token")
        val (cfgHdrs, cfgBody) = if (bSt == 200) bHdrs to bBody else {
            require(bSt == 302 || bSt == 307)
            state = "config-redirect" to bSt
            val loc = java.net.URI(requireNotNull(hdr(bHdrs, "Location"))).also { require(it.isAbsolute && it.scheme?.lowercase() == "https" && it.rawUserInfo == null && it.rawFragment == null && it.host?.lowercase() == "pkg-containers.githubusercontent.com" && (it.port == -1 || it.port == 443) && it.rawAuthority?.lowercase() in setOf("pkg-containers.githubusercontent.com", "pkg-containers.githubusercontent.com:443")) }
            get("config-redirect", loc).also { require(it.first == 200) }.let { it.second to it.third }
        }
        state = "config-verify" to 200
        require((cfgHdrs.allValues("Docker-Content-Digest").isEmpty() || hdr(cfgHdrs, "Docker-Content-Digest") == cfgDigest) && cfgBody.size.toLong() == cfgSize && "sha256:${sha256Hex(cfgBody)}" == cfgDigest && linuxAmd64(strictJson(cfgBody)))
    } catch (e: Throwable) {
        if (e is InterruptedException) Thread.currentThread().interrupt()
        throw IllegalStateException("GHCR anonymous ${state.first} failed for $coord${state.second?.let { " (status=$it)" }.orEmpty()}")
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
    val (v, bucket) = requireVer(opts.req("version")) to opts.req("bucket").also { require(Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$").matches(it)) { "Invalid OSS bucket: $it" } }
    val ep = (if ("endpoint" in opts) opts["endpoint"]!!.singleOrNull() ?: error("Duplicate --endpoint") else "oss-cn-shanghai.aliyuncs.com").lowercase().removePrefix("https://").removeSuffix("/")
    require(ep.length <= 253 && Regex("""^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z](?:[a-z0-9-]{0,61}[a-z0-9])?$""").matches(ep)) { "Invalid OSS endpoint: $ep" }
    val host = (if (bucket == "stream0-kodex-static-sh" && ep == "oss-cn-shanghai.aliyuncs.com") "assets.kodex.stream0.top" else "$bucket.$ep").also { require(runCatching { java.net.URI("https://$it/").host == it }.getOrDefault(false)) { "Invalid host: $it" } }
    val ossBase = listOf("ossutil", "-c", opts.req("config"), "-e", ep, "--retry-times", "1")
    val ossEnv = cleanEnv("OSS_ACCESS_KEY_ID", "OSS_ACCESS_KEY_SECRET", "OSS_SESSION_TOKEN", "OSS_ENDPOINT", "OSS_REGION", *proxyVars)
    withTempDir("kodex-oss-") { tmp ->
        fun uploadImmutable(key: String, raw: ByteArray, rawSha: String, contentType: String, contentEncoding: String?) {
            val bk = listOf("--bucket", bucket, "--key", key)
            fun verifyReadback(stat: String, wireSha: String?) {
                val (len, md5) = requireNotNull(parseOssHead(stat, contentType, contentEncoding, wireSha == null)) { "OSS metadata mismatch for $key: $stat" }
                val dl = Files.createTempFile(tmp, "dl-", ".bin")
                check(exec(listOf("curl", "-q", "-g", "-fsS", "-H", "Accept-Encoding: identity", "-o", "$dl", "-w", "%{http_code}", "https://$host/${encodeOssKey(key)}"), 120, env = cleanEnv(extra = mapOf("HOME" to "$tmp"))).second == "200") { "OSS public readback non-200: $key" }
                val bytes = Files.readAllBytes(dl)
                check(bytes.size.toLong() == len && (md5 == null || md5 == Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("MD5").digest(bytes))) && (wireSha == null || sha256Hex(bytes) == wireSha) && sha256Hex(gunzipOssBytes(bytes)) == rawSha) { "OSS readback mismatch: $key" }
            }
            val (stCode, stOut, stErr) = exec(ossBase + listOf("api", "head-object") + bk, 60, env = ossEnv, checkExit = false)
            if (stCode == 0) return verifyReadback(stOut, null)
            check(isOssHeadMissing(stOut, stErr)) { "Uncertain OSS head-object for $key (rc=$stCode): ${stErr.ifBlank { stOut }}" }
            val wire = gzipBytes(raw)
            val src = Files.write(tmp.resolve(sha256Hex(key.encodeToByteArray()) + ".up").toAbsolutePath().normalize(), wire)
            exec(ossBase + listOf("api", "put-object") + bk + listOf("--body", "file://$src", "--cache-control", "public,max-age=31536000,immutable", "--content-type", contentType, "--forbid-overwrite") + contentEncoding?.let { listOf("--content-encoding", it) }.orEmpty(), 180, env = ossEnv)
            verifyReadback(exec(ossBase + listOf("api", "head-object") + bk, 60, env = ossEnv).second, sha256Hex(wire))
        }
        ZipFile(Path.of(opts.req("jar")).toFile()).use { zip ->
            check(zip.readEntry("kodex-cloud-version.txt").decodeToString().trim() == v) { "JAR version != $v" }
            val webMan = parseObj(zip.readWebEntry("asset-manifest.json"))
            for (a in webMan.getValue("model").jsonObject.getValue("assets").jsonArray.map { it.jsonObject }) {
                val path = a.str("path")
                if (!isOssWebAsset(path, a["policy"]?.jsonPrimitive?.content.orEmpty())) continue
                val raw = zip.readWebEntry(path)
                val sha = a.str("sha256").also { check(it == sha256Hex(raw)) { "Web SHA mismatch: $path" } }
                uploadImmutable("web/$sha/$path", raw, sha, mimeFor(path), "gzip")
            }
            val cliTargetsObj = parseObj(zip.readEntry("static/cli/manifest.json")).getValue("targets").jsonObject
            for (t in cliTargets) {
                val bin = cliBinName(v, t)
                val raw = zstdDecompress(zip.readEntry("static/cli/$bin.zst"))
                val rawSha = cliTargetsObj.getValue(t).jsonObject.str("sha256").also { check(it == sha256Hex(raw)) { "CLI SHA mismatch: $bin" } }
                uploadImmutable("cli/$v/$bin.gz", raw, rawSha, "application/gzip", null)
            }
            opts.opt("public-base-url")?.let { base -> HttpClient.newHttpClient().use { hc -> check(hc.send(HttpRequest.newBuilder(java.net.URI.create("${base.trimEnd('/')}/asset-manifest.json")).GET().build(), HttpResponse.BodyHandlers.ofString()).let { it.statusCode() == 200 && parseObj(it.body().encodeToByteArray())["release"] == webMan["release"] }) { "Public manifest release mismatch" } } }
        }
    }
}
