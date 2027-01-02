package io.github.stream29.kodex.app.web.gate

import io.github.stream29.kodex.frontend.webshell.*
import io.github.stream29.kodex.rpc.models.*
import kotlin.js.*
import kotlin.math.floor
import kotlin.math.max

private const val DISPLAY_NAME_WS: String = "\u0009\u000A\u000B\u000C\u000D\u001C\u001D\u001E\u001F\u0020\u00A0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200A\u2028\u2029\u202F\u205F\u3000"
private val uuidRe: Regex = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
private val backendIdRe: Regex = Regex("^[a-zA-Z0-9._-]{1,128}$")
internal val emailCodeRegex: Regex = Regex("^[0-9]{8}$")
private val nonceRe: Regex = Regex("^(?:0|[1-9][0-9]{0,18})\\.[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
private val diagFieldsRe: Regex = Regex("^(?:error(?:_description)?|message|detail[s]?|cause|reason|code|type|status|route|path|request_?id|diagnostic_?id|line|column|position)$", RegexOption.IGNORE_CASE)
private val bizCodeRe: Regex = Regex("^[A-Z][A-Z0-9_]{0,63}$")
private val proxyMimeRe: Regex = Regex("^(text/html|text/plain)(?:;|$)", RegexOption.IGNORE_CASE)
private val proxySecretRe: Regex = Regex("\\b(?:authorization|bearer|cookie|kodex_session|password|token|secret|verifier|api[_-]?key|email[_-]?code|verification[_-]?code|mac[_-]?key|smtp)\\b|\\bkdx_|\\bsk-", RegexOption.IGNORE_CASE)
private val jsonSplitRe: Regex = Regex(",? (?:[\"'`]|.*? is not valid JSON)")
private val jsonLocRe: Regex = Regex("\\b(?:at position \\d+(?: \\(line \\d+ column \\d+\\))?|(?:at )?line \\d+ column \\d+)\\b")
private val jsonGramRe: Regex = Regex("^(?:JSON\\.parse:|Unexpected|Expected|Unterminated|No number|Bad|Missing|End of data)\\b", RegexOption.IGNORE_CASE)
private val anonFields: List<String> = listOf("token_label", "backend_instance_id", "user_id", "username", "email", "display_name", "tenant_id", "tenant_name", "role")
private val bizEffects: Set<String> = setOf("not_applied", "accepted", "partial", "unknown")
internal val allowedEmailDeliveries: Set<String> = setOf("Submitted", "DeliveryRejected", "DeliveryUnknown")
private val allowedRoles: Set<String> = setOf("owner", "admin", "member")

internal fun isValidNewPassword(p: String): Boolean = p.length in 12..1024 && p.any { it !in DISPLAY_NAME_WS }
internal fun parseOptionalEmailOutcome(raw: String?): Pair<Boolean, String?> = try { true to parseOptionalEmail(raw)?.value } catch (_: IllegalArgumentException) { false to null }
internal fun temporarySessionStatus(s: Int): Boolean = s == 502 || s == 503 || s == 504
internal fun errorNameOf(e: Any?): String? = optStr(e, "name")
internal fun temporaryFetchError(e: Any?): Boolean = errorNameOf(e) in setOf("TypeError", "TimeoutError", "AbortError")
internal fun isConflictError(e: Throwable): Boolean = e is DisplayError && (e.httpStatus == 426 || e.protocolMismatch)

internal fun sameOriginGet(url: Any, accept: String? = null, signal: JsAbortSignal? = null, cache: String = "no-store"): Promise<JsResponse> = fetch(
    url,
    json("method" to "GET", "mode" to "same-origin", "credentials" to "omit", "redirect" to "error", "cache" to cache, "referrerPolicy" to "strict-origin").apply {
        if (accept != null) this["headers"] = json("Accept" to accept)
        if (signal != null) this["signal"] = signal
    },
)

internal fun isDirectOk(r: JsResponse, expectedUrl: String? = null): Boolean =
    r.status == 200 && !r.redirected && r.type != "opaque" && r.type != "opaqueredirect" && (expectedUrl == null || r.url == expectedUrl)

internal fun createCommandNonce(): String {
    val crypto = JsReflect.get(jsGlobal, "crypto")
    val uuid = when {
        hasFn(crypto, "randomUUID") -> callMethod(crypto, "randomUUID").unsafeCast<String>().lowercase()
        hasFn(crypto, "getRandomValues") -> {
            val b = JsUint8Array(16).also { callMethod(crypto, "getRandomValues", it) }
            val d = b.asDynamic()
            d[6] = ((d[6] as Int) and 0x0f) or 0x40
            d[8] = ((d[8] as Int) and 0x3f) or 0x80
            val h = bytesToHexLower(ByteArray(16) { (d[it] as Int).toByte() })
            "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}"
        }
        else -> throw DisplayError("Secure random generation is unavailable in this browser.", effect = "not_applied", notSent = true)
    }
    return "${max(0.0, floor(Date.now())).toLong()}.$uuid".also {
        if (!nonceRe.matches(it)) throw DisplayError("Could not generate a valid command nonce.", effect = "not_applied", notSent = true)
    }
}

internal fun collectSecrets(value: Any?, secrets: MutableSet<String>, depth: Int = 0) {
    if (value == null || jsTypeOf(value) != "object" || depth == 16) return
    for (entry in JsObject.entries(value)) {
        val key = entry[0].unsafeCast<String>()
        val item: Any? = entry[1]
        if (isSecretFieldName(key) || (key.lowercase() == "code" && jsTypeOf(item) == "string" && emailCodeRegex.matches(item.unsafeCast<String>()))) {
            if (jsTypeOf(item) == "string") item.unsafeCast<String>().takeIf { it.isNotEmpty() }?.let(secrets::add)
            else if (key == "credential") optStr(item, "id")?.takeIf { it.isNotEmpty() }?.let(secrets::add)
        }
        collectSecrets(item, secrets, depth + 1)
    }
}

internal fun GateState.diagnosticText(text: String, secrets: Set<String> = emptySet()): String =
    redactDiagnosticText(text, if (deviceCode != null) secrets + deviceCode else secrets)

internal fun GateState.errorDiagnostic(error: Any?, secrets: Set<String> = emptySet()): String {
    val parts = mutableListOf<String>()
    val seen = mutableListOf<Any>()
    var r: Any? = error
    while (r != null && seen.none { it === r }) {
        seen.add(r)
        val name = errorNameOf(r) ?: "Error"
        val text = if (jsTypeOf(r) == "string") r.unsafeCast<String>() else (r as? Throwable)?.message ?: optStr(r, "message")
        parts.add(diagnosticText(if (!text.isNullOrEmpty()) "$name: $text" else name, secrets))
        r = (r as? Throwable)?.cause ?: if (jsTypeOf(r) == "object") JsReflect.get(r, "cause") else null
    }
    return parts.joinToString("\nCaused by: ")
}

internal fun GateState.withDiagnostic(title: String, error: Any?, secrets: Set<String> = emptySet(), effect: String? = null, transportFailure: Boolean = false, notSent: Boolean = false): DisplayError {
    val b = error as? DisplayError
    return DisplayError("$title\n${b?.message ?: errorDiagnostic(error, secrets)}", b?.httpStatus, b?.protocolMismatch == true, b?.errorCode, effect ?: b?.effect, b?.invalidResponse == true, transportFailure || b?.transportFailure == true, notSent || b?.notSent == true)
}

internal fun GateState.errMsg(error: Throwable, fallback: String): String =
    if (error is DisplayError) error.message.orEmpty() else withDiagnostic(fallback, error).message.orEmpty()

internal fun GateState.responseDiagnostic(value: Any?, secrets: Set<String>, depth: Int = 0): String {
    if (value == null) return ""
    val kind = jsTypeOf(value)
    if (kind == "string") return diagnosticText(value.unsafeCast<String>(), secrets)
    if (kind == "number" || kind == "boolean") return value.toString()
    if (depth == 16) return "Response diagnostic nesting exceeds the 16-level limit."
    if (JsArrayStatics.isArray(value)) return value.unsafeCast<Array<Any?>>().mapNotNull { responseDiagnostic(it, secrets, depth + 1).takeIf { s -> s.isNotEmpty() } }.joinToString("\n")
    if (kind != "object") return ""
    return JsObject.entries(value).mapNotNull { e ->
        val k = e[0].unsafeCast<String>()
        if (diagFieldsRe.matches(k) || (depth > 0 && !isSecretFieldName(k))) responseDiagnostic(e[1], secrets, depth + 1).takeIf { it.isNotEmpty() }?.let { "${diagnosticText(k, secrets)}: $it" } else null
    }.joinToString("\n")
}

internal suspend fun sha256Hex(data: Any): String {
    val subtle = cryptoSubtle() ?: throw JsError("WebCrypto unavailable").asThrowable()
    val v = JsUint8Array(callMethod(subtle, "digest", "SHA-256", data).unsafeCast<Promise<JsArrayBuffer>>().await())
    val d = v.asDynamic()
    return bytesToHexLower(ByteArray(v.byteLength) { (d[it] as Int).toByte() })
}

internal fun decodeBase64Url(text: String): JsUint8Array {
    val pad = if (text.length % 4 == 2) "==" else if (text.length % 4 == 3) "=" else ""
    val bin = atob(text.replace('-', '+').replace('_', '/') + pad)
    return JsUint8Array(bin.length).also { out ->
        val d = out.asDynamic()
        for (i in bin.indices) d[i] = bin[i].code
    }
}

internal fun encodeBase64Url(bufferOrView: Any?): String {
    val bytes = when {
        bufferOrView is JsUint8Array -> bufferOrView
        bufferOrView is JsArrayBuffer -> JsUint8Array(bufferOrView)
        bufferOrView != null && JsArrayBuffer.isView(bufferOrView) -> JsUint8Array(JsReflect.get(bufferOrView, "buffer").unsafeCast<JsArrayBuffer>(), JsReflect.get(bufferOrView, "byteOffset").unsafeCast<Int>(), JsReflect.get(bufferOrView, "byteLength").unsafeCast<Int>())
        else -> JsUint8Array(0)
    }
    val d = bytes.asDynamic()
    return btoa(buildString(bytes.byteLength) { for (i in 0 until bytes.byteLength) append(Char((d[i] as Int) and 0xFF)) }).replace('+', '-').replace('/', '_').trimEnd('=')
}

internal suspend fun readBoundedText(response: JsResponse, maxBytes: Int, label: String): String {
    val decoder = JsTextDecoder("utf-8", json("fatal" to true))
    if (hasFn(response.body, "getReader")) {
        val sb = StringBuilder()
        var size = 0
        readBodyStream(response.body) { chunk ->
            size = tryOrNull { appendBoundedChunk(size, chunk.byteLength, maxBytes) } ?: throw DisplayError("$label response exceeds $maxBytes bytes.")
            sb.append(decoder.decode(chunk, json("stream" to true)))
        }
        return sb.append(decoder.decode()).toString()
    }
    if (hasFn(response, "arrayBuffer")) {
        val buf = response.arrayBuffer().await()
        if (buf.byteLength > maxBytes) throw DisplayError("$label response exceeds $maxBytes bytes.")
        return decoder.decode(buf)
    }
    if (hasFn(response, "text")) {
        val raw = response.text().await()
        if (JsTextEncoder().encode(raw).byteLength > maxBytes) throw DisplayError("$label response exceeds $maxBytes bytes.")
        return raw
    }
    return ""
}

internal suspend fun GateState.readBoundedJson(response: JsResponse, maxBytes: Int, sampleProxy: Boolean = false, label: String = "Auth"): dynamic {
    val text = readBoundedText(response, maxBytes, label)
    if (text.trim().isEmpty()) {
        if (response.ok) throw DisplayError("Expected a JSON response, but the body was empty.")
        return null
    }
    return try { JSON.parse<dynamic>(text) } catch (e: Throwable) {
        val ct = headerGet(response, "Content-Type").orEmpty()
        val sample = if (sampleProxy && proxyMimeRe.containsMatchIn(ct) && !proxySecretRe.containsMatchIn(text)) "\n${diagnosticText(text.take(512))}" else ""
        val msg = e.message.orEmpty()
        val reason = jsonSplitRe.split(msg, limit = 2).firstOrNull().orEmpty()
        val loc = jsonLocRe.find(msg)?.value
        val grammar = if (jsonGramRe.containsMatchIn(reason)) reason else "Invalid JSON"
        throw DisplayError("${errorNameOf(e) ?: "SyntaxError"}: $grammar${if (loc != null && !grammar.contains(loc)) " ($loc)" else ""}$sample")
    }
}

internal fun parseSessionIdentity(r: Any?): SessionIdentity? {
    if (r == null || !isPlainObject(r) || optBool(r, "authenticated") != true) {
        if (r != null && isPlainObject(r) && anonFields.any { JsReflect.get(r, it) != null }) throw DisplayError("Anonymous session response must not include account identity fields.")
        return null
    }
    val rawEmail = JsReflect.get(r, "email")
    val email = if (rawEmail == null) null else {
        val s = if (jsTypeOf(rawEmail) == "string") rawEmail.unsafeCast<String>() else null
        val p = s?.let(::parseLoginIdentity) as? LoginIdentity.Email
        if (p == null || p.value != s) throw DisplayError("Invalid account identity in the session response.")
        p.value
    }
    val backendId = optStr(r, "backend_instance_id")?.takeIf(backendIdRe::matches)
    val userId = optStr(r, "user_id")?.takeIf(uuidRe::matches)
    val username = optStr(r, "username")?.takeIf { (parseLoginIdentity(it) as? LoginIdentity.Username)?.value == it }
    val displayName = optStr(r, "display_name")?.takeIf { normalizeDisplayName(it) == it }
    val tenantId = optStr(r, "tenant_id")?.takeIf(uuidRe::matches)
    val tenantName = optStr(r, "tenant_name")?.takeIf { it.isNotBlank() }
    val role = optStr(r, "role")?.takeIf { it in allowedRoles }
    if (backendId == null || userId == null || username == null || displayName == null || tenantId == null || tenantName == null || role == null) throw DisplayError("Invalid account identity in the session response.")
    return SessionIdentity(backendId, userId, username, email, displayName, tenantId, tenantName, role)
}

internal fun parseWorkspaceExit(v: Any?): WorkspaceExitInfo? = if (v == null || !isPlainObject(v)) null else WorkspaceExitInfo(
    optStr(v, "backendInstanceId")?.takeIf(backendIdRe::matches) ?: return null,
    optStr(v, "userId")?.takeIf(uuidRe::matches) ?: return null,
    optStr(v, "tenantId")?.takeIf(uuidRe::matches) ?: return null,
    optStr(v, "role")?.takeIf { it in allowedRoles } ?: return null,
    optStr(v, "kind")?.takeIf { it in setOf("role-changed", "role-changed-cleared", "expired") } ?: return null,
)

internal fun validInvitationPreview(p: Any?): Boolean =
    optStr(p, "expiresAt").let { exp -> !exp.isNullOrBlank() && Date.parse(exp).isFinite() } &&
        !optStr(p, "tenantName").isNullOrBlank() && optStr(p, "role") in allowedRoles && optBool(p, "emailVerificationEnabled") != null

internal fun validEmailCodeResult(r: Any?): Boolean {
    if (r == null || !isPlainObject(r)) return false
    val st = optStr(r, "status") ?: return false
    if (st == "Rejected") return listOf("delivery", "cooldownSeconds", "expiresAt", "cooldownRemainingMillis").all { JsReflect.get(r, it) == null }
    val sec = optInt(r, "cooldownSeconds") ?: return false
    val rem = optInt(r, "cooldownRemainingMillis") ?: return false
    val exp = optStr(r, "expiresAt") ?: return false
    return st in allowedEmailDeliveries && optStr(r, "delivery") == st && sec > 0 && rem >= 0 && rem.toLong() <= sec.toLong() * 1000L && exp.isNotBlank() && Date.parse(exp).isFinite()
}

internal class ReleaseCheckResult(val state: String, val release: String?, val diagnostic: String?)

internal suspend fun GateState.verifyProductionRelease(response: JsResponse): ReleaseCheckResult {
    if (!isProductionManifest || response.status != 200) return ReleaseCheckResult("not-applicable", null, null)
    val h = headerGet(response, "X-Kodex-Web-Release")?.trim().orEmpty()
    if (isHex64(h)) return if (h == docRelease) ReleaseCheckResult("matched", h, null) else ReleaseCheckResult("mismatch", h, "A newer Kodex release is active on the server. Reload to continue.")
    val url = JsUrl("asset-manifest.json", scopeHref)
    return try {
        val resp = sameOriginGet(url, "application/json", timeoutSignalOrNull(10_000)).await()
        if (resp.status != 200) {
            cancelBody(resp)
            return ReleaseCheckResult("proof-failed", null, "${url.pathname}: HTTP ${resp.status}; could not verify Kodex release after missing X-Kodex-Web-Release header.")
        }
        val fresh = optStr(readBoundedJson(resp, MAX_MANIFEST_BYTES, label = "Manifest"), "release")?.takeIf(::isHex64)
            ?: return ReleaseCheckResult("proof-failed", null, "${url.pathname}: invalid release identity while verifying Kodex release.")
        if (fresh == docRelease) ReleaseCheckResult("matched", fresh, null) else ReleaseCheckResult("mismatch", fresh, "A newer Kodex release is active on the server. Reload to continue.")
    } catch (e: Throwable) {
        ReleaseCheckResult("proof-failed", null, withDiagnostic("Could not verify Kodex release from asset-manifest.json.", e).message)
    }
}

internal suspend fun GateState.resolveProtocol(signal: JsAbortSignal? = null): String {
    if (manifestCorrupted) throw DisplayError("Kodex shell manifest is invalid. Reload to continue.")
    docProtocol?.let { return it }
    if (assetMode != "development" || isProductionManifest) throw DisplayError("Kodex shell protocol metadata is missing. Reload to continue.")
    if (signal?.aborted == true) signal.throwIfAborted()
    val v = developmentProtocol ?: run {
        val p = developmentProtocolPromise ?: jsPromise {
            val url = JsUrl("version.txt", scopeHref)
            val resp = try { sameOriginGet(url, "text/plain", timeoutSignalOrNull(10_000)).await() } catch (e: Throwable) { throw withDiagnostic("Could not load the development protocol version (version.txt). Rebuild or reload Kodex and try again.", e) }
            val mime = headerGet(resp, "Content-Type")?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            if (!isDirectOk(resp, url.href) || (mime.isNotEmpty() && mime != "text/plain")) {
                cancelBody(resp)
                throw DisplayError("${url.pathname}: HTTP ${resp.status}; could not load the development protocol version (version.txt).")
            }
            val parsed = readBoundedText(resp, 256, "Version").removeSuffix("\n").removeSuffix("\r")
            if (!isValidProtocolVersion(parsed)) throw DisplayError("${url.pathname}: invalid development protocol version in version.txt.")
            if (developmentProtocol != null && developmentProtocol != parsed) throw DisplayError("Development protocol version mismatch between version.txt and app bundle.")
            developmentProtocol = parsed
            wakePendingUpdate()
            parsed
        }.also { developmentProtocolPromise = it }
        try { p.await() } finally { if (developmentProtocolPromise === p) developmentProtocolPromise = null }
    }
    if (signal?.aborted == true) signal.throwIfAborted()
    return v
}

internal class SessionProbeResult(
    val authenticated: Boolean, val httpStatus: Int, val protocol: String, val tokenLabel: String?,
    val identity: SessionIdentity?, val release: String?, val releaseState: String, val releaseMismatch: Boolean,
    val releaseDiagnostic: String?, val protocolMismatch: Boolean, val protocolDiagnostic: String?,
    val passkeyAvailable: Boolean, val diagnostic: String?,
)

internal suspend fun GateState.authRequest(
    path: String, body: Any? = null, failureMessage: (Int?, String?) -> String, method: String = "GET",
    readJson: Boolean = true, sessionProbe: Boolean = false, workspace: Boolean = false,
    signal: JsAbortSignal? = null, timeoutMs: Int = if (sessionProbe) 15_000 else 10_000, commandNonce: String? = null,
): dynamic {
    val url = JsUrl("api/v1/auth/$path", scopeHref)
    val secrets = LinkedHashSet<String>().also { collectSecrets(body, it) }
    val reqSignal = combineSignals(signal, timeoutSignalOrNull(timeoutMs))
    val headers = json("Accept" to "application/json").apply { if (body != null) this["Content-Type"] = "application/json" }
    headers["X-Kodex-Protocol"] = try { resolveProtocol(reqSignal) } catch (e: Throwable) {
        if (e is DisplayError) throw DisplayError(e.message.orEmpty(), e.httpStatus, e.protocolMismatch, e.errorCode, e.effect ?: "not_applied", e.invalidResponse, e.transportFailure, notSent = true)
        throw withDiagnostic("${failureMessage(null, null)}\nCould not load protocol version.", e, secrets, effect = "not_applied", notSent = true)
    }
    if (commandNonce != null) {
        if (!nonceRe.matches(commandNonce)) throw DisplayError("Invalid command nonce.", effect = "not_applied", notSent = true)
        headers["X-Kodex-Command-Nonce"] = commandNonce
    }
    if (reqSignal?.aborted == true) throw DisplayError("Request was canceled before sending.", effect = "not_applied", notSent = true)
    val response = try {
        fetch(url, json("method" to method, "mode" to "same-origin", "credentials" to "same-origin", "cache" to "no-store", "redirect" to "error", "referrerPolicy" to "strict-origin", "headers" to headers).apply {
            if (body != null) this["body"] = JSON.stringify(body)
            if (reqSignal != null) this["signal"] = reqSignal
        }).await()
    } catch (e: Throwable) {
        val diag = withDiagnostic("${failureMessage(null, null)}\n${url.pathname}: request failed", e, secrets, transportFailure = true)
        if (sessionProbe && temporaryFetchError(e)) throw TemporarySessionError(diag.message.orEmpty())
        throw diag
    }
    if (sessionProbe && response.status == 200 && !isControlledByOwnScope()) {
        staticOrigin = if (!response.redirected && response.url == url.href) canonicalStaticOrigin(headerGet(response, "X-Kodex-Static-Origin")) else null
    }
    if (response.ok && !readJson && !sessionProbe) return cancelBody(response)
    val reqId = headerGet(response, "X-Request-Id")
    fun describe(resultText: String, code: String? = null): String {
        val title = if (response.status == 429 && code != "BUSY") "Too many attempts. Try again later." else failureMessage(response.status, code)
        val reqSuffix = if (!reqId.isNullOrEmpty()) " requestId: $reqId" else ""
        return joinLines(title, diagnosticText("${url.pathname}: HTTP ${response.status}$reqSuffix", secrets), resultText)
    }
    fun invalid(msg: String): Nothing = throw DisplayError(describe(msg), response.status, invalidResponse = true)
    fun anon401(diag: String) = SessionProbeResult(false, 401, "", null, null, null, "not-applicable", false, null, false, null, false, diag)
    val result: dynamic = try { readBoundedJson(response, MAX_AUTH_RESPONSE_BYTES, sessionProbe && temporarySessionStatus(response.status), "Auth") } catch (e: Throwable) {
        val diag = describe(if (e is DisplayError) e.message.orEmpty() else errorDiagnostic(e, secrets))
        if (sessionProbe && response.status == 401) return anon401(diag)
        if (sessionProbe && (temporarySessionStatus(response.status) || (response.ok && temporaryFetchError(e)))) throw TemporarySessionError(diag, response.status)
        throw DisplayError(diag, response.status, protocolMismatch = response.status == 426, invalidResponse = response.ok)
    }
    collectSecrets(result, secrets)
    val errorCode = if (!response.ok) optStr(result, "code")?.takeIf(bizCodeRe::matches) else null
    val effect = if (!response.ok) optStr(result, "effect")?.takeIf { it in bizEffects } else null
    val detail = if (result == null) "" else if (isPlainObject(result)) responseDiagnostic(result, secrets) else "Expected a JSON object in the auth response."
    if (sessionProbe) {
        if (response.status == 401) return anon401(describe(detail))
        val authFlag = optBool(result, "authenticated")
        if (response.ok && authFlag != null) {
            if (workspace && authFlag) {
                if (optStr(result, "business_protocol").isNullOrBlank()) invalid("Invalid session response: 'business_protocol' must be a non-empty string.")
                val rawTokLabel: Any? = JsReflect.get(result, "token_label")
                if (rawTokLabel != null && jsTypeOf(rawTokLabel) != "string") invalid("Invalid session response: 'token_label' must be a string or null.")
                val rawInstId: Any? = JsReflect.get(result, "backend_instance_id")
                if (rawInstId != null && jsTypeOf(rawInstId) != "string") invalid("Invalid session response: 'backend_instance_id' must be a string or null.")
            }
            val rel = verifyProductionRelease(response)
            val proto = if (authFlag) optStr(result, "business_protocol").orEmpty() else ""
            val id = parseSessionIdentity(result)
            val pm = isProductionManifest && authFlag && !docProtocol.isNullOrEmpty() && proto != docProtocol
            return SessionProbeResult(
                authFlag, response.status, proto, if (authFlag) optStr(result, "token_label") else null, id,
                rel.release, rel.state, rel.state == "mismatch", rel.diagnostic, pm,
                if (pm) "Cloud backend business protocol ($proto) is incompatible with this Web client ($docProtocol)." else null,
                optBool(result, "passkey_available") == true,
                if (authFlag) optStr(result, "diagnostic") else detail.takeIf { it.isNotEmpty() }?.let(::describe),
            )
        }
        if (response.ok) invalid("Invalid session response: 'authenticated' must be a boolean.")
        if (temporarySessionStatus(response.status)) throw TemporarySessionError(describe(detail, errorCode), response.status, errorCode, effect)
    } else if (response.ok) {
        fun verifyId(obj: Any?) = try { parseSessionIdentity(obj) } catch (e: Throwable) { invalid(if (e is DisplayError) e.message.orEmpty() else errorDiagnostic(e, secrets)) }
        when (path) {
            "invitations/email-code" -> if (!validEmailCodeResult(result)) invalid("Invalid verification code response.")
            "invitations/accept" -> {
                val st = optStr(result, "status")
                if (!isPlainObject(result) || (st != "Accepted" && st != "Rejected")) invalid("Invalid invitation acceptance response: 'status' must be 'Accepted' or 'Rejected'.")
                if (st == "Rejected") {
                    if (JsReflect.get(result, "session") != null) invalid("Invalid invitation acceptance response: rejected status must not include a session.")
                    return result
                }
                val sess = JsReflect.get(result, "session")
                if (!isPlainObject(sess) || optBool(sess, "authenticated") != true) invalid(joinLines("Invitation acceptance did not confirm authentication.", detail))
                verifyId(sess)
            }
            "login/password", "passkey/login/verify" -> {
                if (optBool(result, "authenticated") != true) invalid(joinLines("Sign-in response did not confirm authentication.", detail))
                verifyId(result)
            }
        }
        return result
    }
    throw DisplayError(describe(detail, errorCode), response.status, protocolMismatch = response.status == 426, errorCode = errorCode, effect = effect)
}

internal suspend fun GateState.fetchSessionProbe(workspace: Boolean = true): SessionProbeResult =
    authRequest("session", failureMessage = { _, _ -> "Could not check the Kodex session." }, sessionProbe = true, workspace = workspace).unsafeCast<SessionProbeResult>()

internal suspend fun GateState.postAuth(path: String, body: Any? = null, failureMessage: (Int?, String?) -> String, readJson: Boolean = true, signal: JsAbortSignal? = null, timeoutMs: Int = 10_000, commandNonce: String? = null): dynamic =
    authRequest(path, body, failureMessage, "POST", readJson, false, false, signal, timeoutMs, commandNonce)

internal suspend fun GateState.logoutRequest() {
    postAuth("logout", failureMessage = { _, _ -> "Sign-out request failed." }, readJson = false)
    announceSessionChange()
}
internal fun GateState.announceSessionChange() = ignoreErrors { authChannel?.postMessage("changed") }
