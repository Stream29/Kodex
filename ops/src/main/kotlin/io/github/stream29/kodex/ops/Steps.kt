package io.github.stream29.kodex.ops
import kotlinx.serialization.json.*
import java.nio.file.*
internal val allowedSqlVars: Set<String> = setOf("operation_id", "baseline_fn_digest", "source_app_versions", "lock_timeout", "statement_timeout", "batch_lock_timeout", "batch_statement_timeout", "batch_max_agents", "dirty_batch_limit", "batch_sleep_ms", "max_batches", "expand_max_bytes", "max_wall_seconds", "wait_writers_timeout_seconds", "max_root_patch_bytes", "r8_ro_owner_role", "fence_old_versions", "fence_allowed_versions", "clean_page_size", "clean_max_roots_per_batch", "clean_max_batch_bytes", "clean_lock_timeout", "clean_wal_rate_bps", "clean_backoff_min_ms", "clean_backoff_max_ms", "clean_max_batches", "clean_max_bytes", "clean_max_wall_seconds", "validate_statement_timeout")
internal fun sqlStepEntry(step: String): String = mapOf("expand" to "expand.sql", "rollback-expand" to "rollback-expand.sql", "upgrade" to "upgrade.sql", "rollback" to "rollback.sql", "switch" to "switch.sql", "clean" to "clean.sql", "contract" to "contract.sql")[step] ?: throw IllegalArgumentException("Unsupported SQL step: $step")
internal fun pgIdentityGuard(sysId: String, dbOid: Long, db: String, user: String, schema: String, schemaOid: Long): String = Triple(requireSafeIdent(db, "pg-db"), requireSafeIdent(user, "pg-user"), requireSafeIdent(schema, "schema")).also { require(Regex("^\\d+$").matches(sysId) && dbOid > 0 && schemaOid > 0) }.let { (d, u, s) ->
    "DO \$\$ BEGIN IF pg_is_in_recovery() OR (SELECT system_identifier::text FROM pg_catalog.pg_control_system()) <> '$sysId' OR current_database() <> '$d' OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_database WHERE oid = $dbOid::oid AND datname = '$d') OR session_user <> '$u' OR current_user <> '$u' OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace WHERE oid = $schemaOid::oid AND nspname = '$s') THEN RAISE EXCEPTION 'pg identity guard failed'; END IF; END \$\$;"
}
internal fun validateSqlVars(step: String, raw: List<String>, bound: Map<String, String>): List<String> = mutableMapOf<String, String>().let { seen ->
    for (kv in raw) (kv.substringBefore('=', "") to kv.substringAfter('=', "")).let { (k, v) -> require('=' in kv && k in allowedSqlVars && seen.put(k, v) == null && Regex("^[A-Za-z0-9._:,/-]{1,128}$").matches(v)) { "Forbidden/invalid --var: $kv" } }
    require("operation_id" in seen && (step !in setOf("expand", "rollback-expand", "upgrade", "rollback", "switch") || Regex("^[0-9a-f]{64}$").matches(seen["baseline_fn_digest"].orEmpty()))) { "Missing operation_id or 64-hex baseline_fn_digest for $step" }
    (bound.entries + seen.entries).flatMap { (k, v) -> listOf("-v", "$k=$v") }
}
internal fun applyStep(opts: Map<String, List<String>>) {
    val (rel, mode) = opts.req("release").also { require(it in setOf("kodex-infra", "kodex-app")) } to opts.req("mode").also { require(it in setOf("roll", "scale-zero", "delete", "l7-only")) }
    val (kc, ctx, ns) = Triple(opts.req("kubeconfig"), opts.req("context"), opts.req("namespace"))
    val (deps, oldUids) = (opts["deployment"].orEmpty() to opts["old-pod-uid"].orEmpty()).also { require(if (mode == "l7-only") opts.opt("l7-pod-uid") != null else it.first.isNotEmpty()) { "Missing target for mode=$mode" } }
    val env = cleanEnv(*proxyVars, extra = mapOf("KUBECONFIG" to kc))
    exec(listOf("helm", "upgrade", "--install", rel, "${Path.of(opts.req("chart")).also { require(Files.isDirectory(it) && it.fileName.toString() == rel) }}", "--kubeconfig", kc, "--kube-context", ctx, "-n", ns, "-f", opts.req("env-values"), "-f", opts.req("current-values"), "--wait", "--timeout", "5m"), 360, env)
    val k = listOf("kubectl", "--kubeconfig", kc, "--context", ctx, "-n", ns)
    fun kJson(vararg args: String) = parseObj(exec(k + args.toList() + listOf("-o", "json"), 60, env).second.encodeToByteArray())
    fun waitNoPods(dep: String) = exec(k + listOf("wait", "--for=delete", "pod", "-l", "app.kubernetes.io/name=$dep", "--timeout=5m"), 360, env).also { check(exec(k + listOf("get", "pods", "-l", "app.kubernetes.io/name=$dep", "-o", "name"), 60, env).second.isBlank()) { "Pods remain for $dep" } }
    for (dep in deps) when (mode) {
        "roll" -> {
            exec(k + listOf("rollout", "status", "deployment/$dep", "--timeout=5m"), 360, env)
            val sel = opts.opt("new-pod-selector") ?: activeRsSelector(kJson("get", "deployment/$dep"), kJson("get", "rs", "-l", "app.kubernetes.io/name=$dep"), dep)
            check(exec(k + listOf("get", "pods", "-l", sel, "-o", "name"), 60, env).second.isNotBlank()) { "No new pods for $sel" }
            exec(k + listOf("wait", "--for=condition=Ready", "pod", "-l", sel, "--timeout=5m"), 360, env)
        }
        "scale-zero" -> exec(k + listOf("rollout", "status", "deployment/$dep", "--timeout=5m"), 360, env).also { check(kJson("get", "deployment/$dep").getValue("spec").jsonObject.num("replicas") == 0L) { "$dep replicas != 0" } }.also { waitNoPods(dep) }
        "delete" -> exec(k + listOf("get", "deployment/$dep"), 60, env, checkExit = false).let { (rc, o, e) -> check(rc != 0 && isNotFoundOutput("$o\n$e")) { "Expected deleted deployment/$dep" } }.also { waitNoPods(dep) }
    }
    if (mode == "l7-only") exec(k + listOf("get", "configmap/kodex-l7"), 60, env).also { check(isPodReadyWithUid(kJson("get", "pods", "-l", "app.kubernetes.io/name=kodex-l7"), opts.req("l7-pod-uid"))) { "kodex-l7 pod UID/Ready mismatch" } }
    for (raw in oldUids.filter { ':' in it }) exec(k + listOf("get", "pod/${raw.substringBefore(':')}", "-o", "json"), 60, env, checkExit = false).takeIf { it.first == 0 && parseObj(it.second.encodeToByteArray()).getValue("metadata").jsonObject.str("uid") == raw.substringAfter(':') }?.let { exec(k + listOf("wait", "--for=delete", "pod/${raw.substringBefore(':')}", "--timeout=5m"), 360, env, checkExit = false).let { (rc, o, e) -> check(rc == 0 || isNotFoundOutput("$o\n$e")) { "Old pod wait failed: $e" } } }
    if (oldUids.isNotEmpty()) check(oldUids.map { it.substringAfter(':') }.none { it in kJson("get", "pods").getValue("items").jsonArray.mapNotNull { p -> p.jsonObject["metadata"]?.jsonObject?.get("uid")?.jsonPrimitive?.content }.toSet() }) { "Old pod UID still present" }
}
private fun withPgTarget(opts: Map<String, List<String>>, defaultPwEnv: String, block: (List<String>, String, Map<String, String>, Map<String, String>, String) -> Unit) {
    val (db, user, schema) = Triple(requireSafeIdent(opts.req("pg-db"), "pg-db"), requireSafeIdent(opts.req("pg-user"), "pg-user"), requireSafeIdent(opts.req("schema"), "schema"))
    val (appRole, roRole) = requireSafeIdent(opts.opt("app-role") ?: opts.req("pg-app-role"), "app-role") to requireSafeIdent(opts.opt("ro-role") ?: opts.req("pg-ro-user"), "ro-role")
    val pw = (opts.opt("pg-password-env")?.let(System::getenv) ?: System.getenv(defaultPwEnv) ?: System.getenv("PGPASSWORD"))?.takeIf(String::isNotEmpty) ?: error("Missing PG password env")
    val guard = pgIdentityGuard(opts.req("pg-system-id"), opts.req("pg-db-oid").toLong(), db, user, schema, opts.req("schema-oid").toLong())
    block(listOf("psql", "-X", "-v", "ON_ERROR_STOP=1", "-h", opts.req("pg-host"), "-p", opts.req("pg-port"), "-U", user, "-d", db), guard, mapOf("expected_db" to db, "target_schema" to schema, "app_role" to appRole, "read_only_role" to roRole), cleanEnv(extra = mapOf("PGPASSWORD" to pw) + listOfNotNull(opts.opt("pg-ssl-mode")?.let { "PGSSLMODE" to it })), pw)
}
internal fun sqlStep(opts: Map<String, List<String>>) = withPgTarget(opts, "PGPASSWORD") { psql, guard, bound, psqlEnv, _ ->
    val step = require("file" !in opts) { "Arbitrary --file forbidden" }.let { opts.opt("step") ?: opts["_pos"]?.firstOrNull() ?: error("Missing SQL step") }
    val sqlFile = Path.of(opts.req("bundle-dir")).toAbsolutePath().normalize().also { require(Files.isDirectory(it)) { "Missing bundle dir: $it" } }.let { r -> r.resolve(sqlStepEntry(step)).normalize().also { require(it.parent == r && Files.isRegularFile(it)) { "Missing SQL file: $it" } } }
    exec(psql + validateSqlVars(step, opts["var"].orEmpty(), bound) + listOf("-c", guard, "-f", "$sqlFile"), opts.opt("timeout-sec")?.toLong() ?: 1800, psqlEnv).also { println("Completed sql step $step ($sqlFile)") }
}
internal fun verifyDbStep(opts: Map<String, List<String>>) = withPgTarget(opts, "KODEX_PG_PASSWORD") { psql, guard, bound, psqlEnv, pw ->
    exec(psql + listOf("-c", guard), 60, psqlEnv)
    exec(listOf("java", "-jar", "${Path.of(opts.req("jar")).also { require(Files.isRegularFile(it)) }}", "migrate", "--verify-only", "--pg-host", opts.req("pg-host"), "--pg-port", opts.req("pg-port"), "--pg-database", bound.getValue("expected_db"), "--pg-user", opts.req("pg-user"), "--pg-app-role", bound.getValue("app_role"), "--pg-ro-user", bound.getValue("read_only_role")) + opts.opt("pg-ssl-mode")?.let { listOf("--pg-ssl-mode", it) }.orEmpty() + listOf("--pg-schema", bound.getValue("target_schema"), "--pg-pool-max-size", "2"), 300, cleanEnv(extra = mapOf("KODEX_PG_PASSWORD" to pw)))
}
