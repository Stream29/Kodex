package io.github.stream29.kodex.integrationtest

import com.charleskorn.kaml.*
import java.net.URI
import java.net.http.*
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import java.time.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.*

internal data class TenantSpec(val user: String, val pass: String, val env: Map<String, String>, val authFile: Path)
internal data class RunCtx(val root: Path, val logs: Path, val installDir: Path, val workCwd: Path, val deadline: Instant, val baseUrl: String, val stub: ResponsesStub, val stubKey: String, val t1: TenantSpec, val t2: TenantSpec, val shortId: String, val priorMarker: String, val t1Mark: String, val t2Mark: String, var daemon: Process? = null, var kodex: Path)
internal fun mkTenant(base: Path, tmp: Path, pathEnv: String, user: String, pass: String): TenantSpec = Triple(mk0700(base.resolve("home")), mk0700(base.resolve("kodex")), mk0700(base.resolve("xdg"))).let { (h, k, x) ->
    TenantSpec(user, pass, mapOf("HOME" to "$h", "KODEX_HOME" to "$k", "KODEX_AUTH_CONFIG" to "${k.resolve("auth.yml")}", "XDG_CONFIG_HOME" to "$x", "XDG_CACHE_HOME" to "$x", "XDG_DATA_HOME" to "$x", "TMPDIR" to "$tmp", "PATH" to pathEnv, "KODEX_ALLOW_INSECURE_LOOPBACK" to "1"), k.resolve("auth.yml"))
}
internal fun <T> poll(deadline: Instant, maxSec: Long, stepMs: Long = 150, checkFn: () -> T?): T {
    val end = minOf(deadline, Instant.now().plusSeconds(maxSec))
    while (Instant.now().isBefore(end)) {
        checkFn()?.let { return it }
        Duration.between(Instant.now(), end).toMillis().takeIf { it > 0L }?.let { Thread.sleep(minOf(stepMs, it)) }
    }
    error("Poll timeout ${maxSec}s")
}
private val IDLE_STATES = setOf("completed_success", "completed_failure", "awaiting_user_input", "idle", "stopped")
private val TOKEN_RE = Regex("--token\\s+'?([^\\s']+)'?")
private val logSeq = AtomicInteger(0)
internal fun evaluateAutoCompactThresholds(ctx: Int, pct: Int, soft: Int, belowUsed: Int, belowCp: Int, aboveUsed: Int, postCp: Int, postUsed: Int): Boolean = ((ctx * pct) / 100).let { hard -> soft in 1 until hard && belowUsed in 1 until soft && belowCp == 0 && aboveUsed in soft until hard && postCp > belowCp && postUsed in 1 until aboveUsed }
private fun cliRaw(c: RunCtx, t: TenantSpec, vararg args: String, stdin: String? = null, maxSec: Long = 20, expectZero: Boolean = true): Pair<Int, String> = runExec(listOf("${c.kodex}") + args, t.env, c.workCwd, c.logs.resolve("cli-${logSeq.incrementAndGet()}.log"), c.deadline, maxSec, stdin, expectZero)
private fun cliJson(c: RunCtx, t: TenantSpec, vararg args: String, stdin: String? = null, maxSec: Long = 20): JsonObject = Json.parseToJsonElement(cliRaw(c, t, *args, stdin = stdin, maxSec = maxSec).second.trim().lines().last { it.trim().startsWith("{") }).jsonObject.let { (it["result"] as? JsonObject) ?: it }
private fun jStr(o: JsonObject, k: String): String = o[k]?.jsonPrimitive?.contentOrNull.orEmpty()
private fun jInt(o: JsonObject, k: String): Int = o[k]?.jsonPrimitive?.intOrNull ?: error("Missing int '$k'")
private fun finalTexts(read: JsonObject): List<String> = read["groups"]?.jsonArray.orEmpty().flatMap { g -> g.jsonObject["commits"]?.jsonArray.orEmpty().filter { jStr(it.jsonObject, "commit_type") == "AssistantMessage.Final" }.flatMap { cm -> cm.jsonObject["payload"]?.jsonObject?.get("content")?.jsonArray.orEmpty().mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull } } }
private fun compactionPoints(read: JsonObject): Int = read["groups"]?.jsonArray.orEmpty().sumOf { g -> g.jsonObject["commits"]?.jsonArray.orEmpty().count { jStr(it.jsonObject, "commit_type") == "CompactionPoint" } }
private fun waitIdle(c: RunCtx, aid: Int, minTurn: Int = 0): JsonObject = poll(c.deadline, 30) { cliJson(c, c.t1, "agent", "status", "--agent", "$aid").takeIf { jStr(it["state"]!!.jsonObject, "type") in IDLE_STATES && jInt(it, "turn_clock") >= minTurn } }
private fun envStatus(c: RunCtx, envName: String): String? = cliJson(c, c.t1, "environment", "list")["items"]?.jsonArray.orEmpty().firstOrNull { jStr(it.jsonObject, "env_name") == envName }?.jsonObject?.let { jStr(it, "status") }
private fun runScriptCheck(c: RunCtx, envName: String, expectedEnvId: String, marker: String): String {
    val sp = cliJson(c, c.t1, "script", "spawn", "--env", envName, "--cwd", "${c.workCwd}", "printf '%s\\n' $marker")
    val ref = jStr(sp, "ref").also { check(it.isNotEmpty() && jStr(sp, "environmentId") == expectedEnvId) { "script spawn mismatch: $sp" } }
    poll(c.deadline, 20) {
        val det = cliJson(c, c.t1, "script", "details", ref)
        check(jStr(det, "environmentId") == expectedEnvId) { "script details env drift: $det" }
        val lc = det["lifecycle"]!!.jsonObject
        if (jStr(lc, "type") == "exited") jInt(lc, "exitCode").also { check(it == 0) { "script rc=$it" } } else null
    }
    check(marker in cliRaw(c, c.t1, "script", "read", ref).second) { "script read missing '$marker'" }
    return ref
}
internal fun verifyDualTenantSql(c: RunCtx) {
    check("agents" in cliJson(c, c.t1, "agent", "sql", "--schema").toString()) { "agent sql --schema missing agents" }
    val r1 = cliJson(c, c.t1, "agent", "sql", "--query", "SELECT agent_id, name FROM agents ORDER BY agent_id").toString()
    val r2 = cliJson(c, c.t2, "agent", "sql", "--query", "SELECT agent_id, name FROM agents ORDER BY agent_id").toString()
    check(c.t1Mark in r1 && c.t2Mark !in r1 && c.t2Mark in r2 && c.t1Mark !in r2) { "Dual-tenant SQL isolation failed" }
}
internal fun verifyPostContract(c: RunCtx, priorAgentId: Int) {
    check(finalTexts(cliJson(c, c.t1, "agent", "read", "--agent", "$priorAgentId")).any { c.priorMarker in it }) { "Prior marker lost after contract" }
    verifyDualTenantSql(c)
}
internal fun runJourney(c: RunCtx): Int {
    for (t in listOf(c.t1, c.t2)) cliRaw(c, t, "config", "login", "--backend-url", c.baseUrl, "--login", t.user, "--stdin", stdin = "${t.pass}\n")
    val envName = "smoke-env-${c.shortId.take(8)}"
    val token = TOKEN_RE.find(jStr(cliJson(c, c.t1, "environment", "connect", "--scope", "user", "--name", envName, "--foreground"), "unix_command"))?.groupValues?.get(1) ?: error("Missing connect token")
    val resp = Duration.ofMillis(remMs(c.deadline, 10_000L)).let { t -> HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(t).build().use { it.send(HttpRequest.newBuilder(URI.create("${c.baseUrl}/connect.sh")).timeout(t).GET().build(), HttpResponse.BodyHandlers.ofByteArray()) } }
    check(resp.statusCode() == 200) { "connect.sh HTTP ${resp.statusCode()}" }
    val connectSh = Files.write(c.root.resolve("connect.sh"), resp.body()).also { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------")) }
    c.daemon = startProc(listOf("sh", "$connectSh", "--install-dir", "${c.installDir}", "--token", token, "--name", envName, "--scope", "user", "--foreground"), c.t1.env, c.workCwd, c.logs.resolve("daemon-1.log"))
    val installed = c.installDir.resolve("kodex")
    poll(c.deadline, 45, 250) {
        check(checkNotNull(c.daemon).isAlive) { "connect.sh daemon exited early" }
        if (Files.isExecutable(installed)) {
            c.kodex = installed
            Unit.takeIf { envStatus(c, envName) == "online" }
        } else null
    }
    cliRaw(c, c.t1, "launcher", "status")
    val envId = Yaml.default.parseToYamlNode(Files.readString(c.t1.authFile)).yamlMap.get<YamlMap>("daemon")?.getScalar("environment_id")?.content ?: error("Missing daemon.environment_id")
    val priorAgentId = cliJson(c, c.t1, "agent", "list")["items"]!!.jsonArray.first { jStr(it.jsonObject, "name") == "prior-snapshot-t1-${c.t1Mark}" }.jsonObject.let { jInt(it, "agent_id") }
    check(finalTexts(cliJson(c, c.t1, "agent", "read", "--agent", "$priorAgentId")).any { c.priorMarker in it }) { "Prior history missing" }
    check(jStr(cliJson(c, c.t1, "agent", "config", "get", "--agent", "$priorAgentId"), "cwd") == "prior-old-env-t1-${c.shortId}:/prior/old/cwd/t1") { "Unexpected prior cwd" }
    cliJson(c, c.t1, "agent", "config", "set", "--agent", "$priorAgentId", "--cwd", "$envName:${c.workCwd}", "--resume", "false")
    val priorTurn = jInt(waitIdle(c, priorAgentId), "turn_clock")
    val contMark = "CONT_${randHex(5)}"
    c.stub.enqueue("slot-a", TurnPlan(listOf("migrated-reply-$contMark")))
    cliJson(c, c.t1, "agent", "submit", "--agent", "$priorAgentId", "--message", "continue prior")
    check(jStr(waitIdle(c, priorAgentId, priorTurn + 1)["state"]!!.jsonObject, "type") == "completed_success") { "Prior continuation failed" }
    check(finalTexts(cliJson(c, c.t1, "agent", "read", "--agent", "$priorAgentId")).any { contMark in it }) { "Prior continuation reply missing" }
    val m1 = "M1C1_${randHex(5)}"
    val ref1 = runScriptCheck(c, envName, envId, m1)
    killTree(c.daemon)
    poll(c.deadline, 20, 200) { Unit.takeIf { envStatus(c, envName) == "offline" } }
    c.daemon = startProc(listOf("${c.kodex}", "daemon", "run", "--config", "${c.t1.authFile}", "--allow-insecure-local"), c.t1.env, c.workCwd, c.logs.resolve("daemon-2.log"))
    poll(c.deadline, 30, 200) { Unit.takeIf { envStatus(c, envName) == "online" } }
    check(jStr(cliJson(c, c.t1, "script", "details", ref1), "environmentId") == envId) { "Reconnect details failed" }
    runScriptCheck(c, envName, envId, "M1C2_${randHex(5)}")
    verifyDualTenantSql(c)
    val sentinel = "ACP42_${randHex(5)}"
    val acpSh = Files.writeString(c.workCwd.resolve("acp_fail.sh"), "#!/bin/sh\nprintf '%s\\n' '$sentinel' >&2\nexit 42\n").also { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------")) }
    val acpId = "acp-fail-${randHex(4)}"
    val (acpRc, acpOut) = cliRaw(c, c.t1, "acp", "client", "add", "--id", acpId, "--name", acpId, "--env", envName, "--command", "$acpSh", "--probe", maxSec = 15, expectZero = false)
    check(acpRc != 0 && acpId in acpOut && (sentinel in acpOut || "42" in acpOut)) { "ACP probe must fail explicitly: rc=$acpRc" }
    fun addProv(slot: String, label: String, ov: String? = null): String = cliJson(c, c.t1, *(listOf("llm", "add-codex-api", "--label", label, "--base-url", c.stub.baseUrl(slot), "--stdin") + (ov?.let { listOf("--model-override", it) } ?: emptyList())).toTypedArray(), stdin = "${c.stubKey}\n").let { jStr(it, "id").ifEmpty { jStr(it, "provider_id") } }
    val provA = addProv("slot-a", "slot-a-${randHex(3)}")
    val provB = addProv("slot-b", "slot-b-${randHex(3)}")
    val singleMark = "S1B_${randHex(5)}"
    c.stub.enqueue("slot-a", TurnPlan(listOf("reply-$singleMark " + "detail-segment ".repeat(40))))
    val aid = jInt(cliJson(c, c.t1, "session", "spawn", "--name", "s1b-${randHex(3)}", "--cwd", "$envName:${c.workCwd}", "--provider", provA, "--model", "smoke-model-a", "--reasoning-effort", "medium", "--message", "ping $singleMark " + "history-segment ".repeat(40)), "agent_id")
    val st1 = waitIdle(c, aid, 1)
    check(jStr(st1["state"]!!.jsonObject, "type") == "completed_success" && finalTexts(cliJson(c, c.t1, "agent", "read", "--agent", "$aid")).count { singleMark in it } == 1) { "1B single turn failed" }
    val rc0 = jInt(st1, "revert_clock")
    val cmd1 = jStr(cliJson(c, c.t1, "agent", "compact", "--agent", "$aid"), "command_id")
    val cs1 = poll(c.deadline, 30) { cliJson(c, c.t1, "agent", "status", "--agent", "$aid", "--compact-command", cmd1, "--revert-clock", "$rc0").takeIf { jStr(it, "status") != "queued" } }
    check(jStr(cs1, "status") == "compacted" && jInt(cs1, "checkpoint_index") > 0) { "Idle compact failed: $cs1" }
    waitIdle(c, aid)
    val g1 = Gate()
    c.stub.enqueue("slot-a", TurnPlan(listOf("mid-1 " + "mid-detail ".repeat(40), "mid-2"), gate = g1))
    cliJson(c, c.t1, "agent", "submit", "--agent", "$aid", "--message", "mid compact turn " + "mid-segment ".repeat(40))
    check(g1.entered.await(remMs(c.deadline, 15_000L), TimeUnit.MILLISECONDS)) { "Mid-compact gate not entered: ${cliJson(c, c.t1, "agent", "status", "--agent", "$aid")}" }
    val cmd2 = jStr(cliJson(c, c.t1, "agent", "compact", "--agent", "$aid"), "command_id")
    g1.release.countDown()
    val cs2 = poll(c.deadline, 30) { cliJson(c, c.t1, "agent", "status", "--agent", "$aid", "--compact-command", cmd2, "--revert-clock", "$rc0").takeIf { jStr(it, "status") != "queued" } }
    check(jStr(cs2, "status") == "compacted" && jInt(cs2, "checkpoint_index") > 0) { "Mid-stream compact failed: $cs2" }
    val preHoTurn = jInt(waitIdle(c, aid), "turn_clock")
    val g2 = Gate()
    val (unfinished, handed) = "UNFIN_${randHex(5)}" to "HANDED_${randHex(5)}"
    c.stub.enqueue("slot-a", TurnPlan(listOf("partial-old "), gate = g2))
    c.stub.enqueue("slot-b", TurnPlan(listOf("done-$handed")))
    cliJson(c, c.t1, "agent", "submit", "--agent", "$aid", "--message", "work $unfinished")
    check(g2.entered.await(remMs(c.deadline, 15_000L), TimeUnit.MILLISECONDS)) { "Handoff gate not entered" }
    val seqSw = c.stub.seq()
    cliJson(c, c.t1, "agent", "config", "set", "--agent", "$aid", "--resume", "true", "--provider", provB, "--model", "smoke-model-b", "--reasoning-effort", "medium")
    g2.release.countDown()
    check(jStr(waitIdle(c, aid, preHoTurn + 1)["state"]!!.jsonObject, "type") == "completed_success") { "Cross-binding handoff failed" }
    val cfgHo = cliJson(c, c.t1, "agent", "config", "get", "--agent", "$aid")["llm_config"]!!.jsonObject.let { (it["value"] as? JsonObject) ?: it }
    check(jStr(cfgHo, "providerId") == provB && jStr(cfgHo, "model") == "smoke-model-b" && c.stub.records("slot-a", seqSw).isEmpty() && c.stub.records("slot-b", seqSw).any { unfinished in it.body } && finalTexts(cliJson(c, c.t1, "agent", "read", "--agent", "$aid")).any { handed in it }) { "Cross-binding handoff assertions failed" }
    val provAc = addProv("slot-b", "ac-${randHex(3)}", "smoke-model-b:ctx=10000,pct=90,auto_compact=6000")
    c.stub.enqueue("slot-b", TurnPlan(listOf("ac-below")))
    val acId = jInt(cliJson(c, c.t1, "session", "spawn", "--name", "ac-${randHex(3)}", "--cwd", "$envName:${c.workCwd}", "--provider", provAc, "--model", "smoke-model-b", "--reasoning-effort", "medium", "--message", "short seed"), "agent_id")
    val ac1 = waitIdle(c, acId, 1).also { check(jStr(it["state"]!!.jsonObject, "type") == "completed_success") { "ac1 failed: $it" } }
    val ac1Read = cliJson(c, c.t1, "agent", "read", "--agent", "$acId")
    val ac1Head = ac1Read["head_index"]!!.jsonPrimitive.long
    c.stub.enqueue("slot-b", TurnPlan(listOf("ac-above"), extraOut = 700))
    cliJson(c, c.t1, "agent", "submit", "--agent", "$acId", "--message", "kodex-history-token-block ".repeat(140))
    val ac2 = waitIdle(c, acId, jInt(ac1, "turn_clock") + 1).also { check(jStr(it["state"]!!.jsonObject, "type") == "completed_success") { "ac2 failed: $it" } }
    val ac2Read = cliJson(c, c.t1, "agent", "read", "--agent", "$acId")
    val aboveTok = (ac2["context_window"] as? JsonObject)?.get("used_tokens")?.jsonPrimitive?.intOrNull ?: ac2Read["groups"]?.jsonArray.orEmpty().filter { it.jsonObject["commit_index"]!!.jsonPrimitive.long > ac1Head }.flatMap { it.jsonObject["commits"]?.jsonArray.orEmpty() }.filter { jStr(it.jsonObject, "commit_type") == "Log.ProviderRequest" }.mapNotNull { (it.jsonObject["payload"] as? JsonObject)?.get("total_tokens")?.jsonPrimitive?.intOrNull }.lastOrNull() ?: error("No ac2 usage: ac1=${ac1["context_window"]} ac2=${ac2["context_window"]}")
    val acCont = "ACOK_${randHex(5)}"
    c.stub.enqueue("slot-b", TurnPlan(listOf("ac-cont-$acCont")))
    cliJson(c, c.t1, "agent", "submit", "--agent", "$acId", "--message", "trigger auto compact")
    val ac3 = waitIdle(c, acId, jInt(ac2, "turn_clock") + 1).also { check(jStr(it["state"]!!.jsonObject, "type") == "completed_success") { "ac3 failed: $it" } }
    val ac3Read = cliJson(c, c.t1, "agent", "read", "--agent", "$acId")
    check(jInt(ac1["context_window"]!!.jsonObject, "effective_window_tokens") == 9000 && evaluateAutoCompactThresholds(10000, 90, 6000, jInt(ac1["context_window"]!!.jsonObject, "used_tokens"), compactionPoints(ac1Read), aboveTok, compactionPoints(ac3Read), jInt(ac3["context_window"]!!.jsonObject, "used_tokens")) && finalTexts(ac3Read).any { acCont in it }) { "Auto-compact comparison failed: ac1=${ac1["context_window"]} ac2=${ac2["context_window"]} ac3=${ac3["context_window"]} above=$aboveTok cp1=${compactionPoints(ac1Read)} cp3=${compactionPoints(ac3Read)}" }
    val baseTurn = jInt(waitIdle(c, aid), "turn_clock")
    val (preMark, preOk) = "PRE_${randHex(5)}" to "PREOK_${randHex(5)}"
    val seqPre = c.stub.seq()
    c.stub.enqueue("slot-b", TurnPlan(emptyList(), mode = "eof_before"))
    c.stub.enqueue("slot-b", TurnPlan(listOf("recovered-$preOk")))
    cliJson(c, c.t1, "agent", "submit", "--agent", "$aid", "--message", "pre-eof $preMark")
    val stPre = waitIdle(c, aid, baseTurn + 1)
    check(jStr(stPre["state"]!!.jsonObject, "type") == "completed_success" && c.stub.records("slot-b", seqPre).count { preMark in it.body } >= 2 && finalTexts(cliJson(c, c.t1, "agent", "read", "--agent", "$aid")).count { preOk in it } == 1) { "Pre-visible EOF recovery failed" }
    val (postMark, partMark, fuMark) = Triple("POST_${randHex(5)}", "PART_${randHex(5)}", "FU_${randHex(5)}")
    val seqPost = c.stub.seq()
    c.stub.enqueue("slot-b", TurnPlan(listOf("partial-$partMark"), mode = "eof_after"))
    cliJson(c, c.t1, "agent", "submit", "--agent", "$aid", "--message", "post-eof $postMark")
    val stPost = waitIdle(c, aid, jInt(stPre, "turn_clock") + 1)
    val postState = stPost["state"]!!.jsonObject
    check(jStr(postState, "type") == "completed_failure" && postState["cancelled"]?.jsonPrimitive?.booleanOrNull == false && c.stub.records("slot-b", seqPost).count { postMark in it.body } == 1) { "Post-visible EOF must fail once without silent retry" }
    c.stub.enqueue("slot-b", TurnPlan(listOf("followup-$fuMark")))
    cliJson(c, c.t1, "agent", "submit", "--agent", "$aid", "--message", "followup after eof")
    check(jStr(waitIdle(c, aid, jInt(stPost, "turn_clock") + 1)["state"]!!.jsonObject, "type") == "completed_success") { "Followup after EOF failed" }
    val rdPost = finalTexts(cliJson(c, c.t1, "agent", "read", "--agent", "$aid"))
    check(rdPost.count { partMark in it } <= 1 && rdPost.any { fuMark in it }) { "Post-visible partial output duplicated or followup missing" }
    return priorAgentId
}
