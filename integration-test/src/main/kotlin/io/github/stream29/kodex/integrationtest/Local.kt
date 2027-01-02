package io.github.stream29.kodex.integrationtest
import io.lettuce.core.*
import io.lettuce.core.api.StatefulRedisConnection
import java.net.URI
import java.net.http.*
import java.nio.file.*
import java.sql.*
import java.time.*
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
internal data class PgEndpoint(val host: String, val port: Int, val db: String, val jdbcUrl: String)
internal data class RedisEndpoint(val host: String, val port: Int, val uri: String, val user: String?, val password: String?)
private class RunState(var pgId: Triple<String, Long, Long>? = null, var redisRunId: String? = null, var redisLocked: Boolean = false, var backend: Process? = null, var stub: ResponsesStub? = null, var ctx: RunCtx? = null, var primary: Throwable? = null, val cleanErrs: MutableList<Throwable> = mutableListOf())
private val anyReapFailed = java.util.concurrent.atomic.AtomicBoolean(false)
private fun safeUri(raw: String, label: String): URI = runCatching { URI(raw) }.getOrElse { throw IllegalArgumentException("Invalid $label") }
internal fun parseLocalPgUrl(raw: String): PgEndpoint = safeUri(raw.trim().removePrefix("jdbc:"), "PG_URL").let { u ->
    require(u.scheme == "postgresql" && u.host == "127.0.0.1" && u.port > 0 && u.rawQuery == null && u.userInfo == null && u.fragment == null && u.path == "/kodex_test") { "Invalid PG_URL" }
    PgEndpoint(u.host, u.port, "kodex_test", "jdbc:postgresql://${u.host}:${u.port}/kodex_test?sslmode=disable") }
internal fun parseLocalRedisUrl(raw: String, envPassword: String?): RedisEndpoint = safeUri(raw.trim(), "REDIS_URL").let { u ->
    require(u.scheme == "redis" && u.host == "127.0.0.1" && u.port > 0 && u.rawQuery == null && u.fragment == null && u.path.ifEmpty { "/0" } == "/0") { "Invalid REDIS_URL" }
    val (user, urlPass) = u.userInfo?.substringBefore(':')?.takeIf(String::isNotEmpty) to u.userInfo?.substringAfter(':', "")?.ifEmpty { null }
    require(urlPass == null || envPassword.isNullOrBlank() || urlPass == envPassword) { "Conflicting Redis passwords" }
    RedisEndpoint(u.host, u.port, "redis://${user?.let { "$it@" }.orEmpty()}${u.host}:${u.port}/0", user, envPassword?.ifBlank { null } ?: urlPass) }
internal fun redisKeyspaceDbs(info: String): Set<String> = Regex("(?m)^(db\\d+):").findAll(info).map { it.groupValues[1] }.toSet()
internal fun canCleanRedis(locked: Boolean, runIdOk: Boolean, lockValOk: Boolean, ks: String): Boolean = locked && runIdOk && lockValOk && "# Keyspace" in ks && redisKeyspaceDbs(ks).all { it == "db0" }
internal fun canCleanAfterReap(reapFailed: Boolean, longLivedReaped: Boolean): Boolean = !reapFailed && longLivedReaped
internal fun validateRoles(maint: String, app: String, ro: String) = require(listOf(maint, app, ro).let { it.all(Regex("^[a-z_][a-z0-9_]{0,62}$")::matches) && it.toSet().size == 3 }) { "Need 3 distinct safe PG roles" }
internal fun checkNotUnderTmp(path: Path) = path.toAbsolutePath().normalize().toString().let { n -> require(listOf("/tmp", "/private/tmp", "/var/tmp").none { n == it || n.startsWith("$it/") }) { "Root under /tmp forbidden: $n" } }
internal fun randHex(bytes: Int): String = ByteArray(bytes).also(java.security.SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
internal fun envOpt(name: String, default: String): String = System.getenv(name)?.trim()?.ifEmpty { null } ?: default
private fun envReq(name: String): String = System.getenv(name)?.trim()?.takeIf(String::isNotEmpty) ?: error("Missing env $name")
internal fun remMs(deadline: Instant, maxMs: Long, now: Instant = Instant.now()): Long = minOf(maxMs, Duration.between(now, deadline).toMillis()).also { check(it > 0L) { "Budget exhausted" } }
internal fun remSec(deadline: Instant, maxSec: Long): Int = maxOf(1L, (remMs(deadline, maxSec * 1000L) + 999L) / 1000L).toInt()
internal fun startProc(cmd: List<String>, env: Map<String, String>, cwd: Path, log: Path): Process = ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).apply { environment().also(MutableMap<String, String>::clear).putAll(env) }.start()
internal fun runExec(cmd: List<String>, env: Map<String, String>, cwd: Path, log: Path, deadline: Instant, maxSec: Long, stdin: String? = null, expectZero: Boolean = true): Pair<Int, String> {
    val waitMs = remMs(deadline, maxSec * 1000L)
    val proc = startProc(cmd, env, cwd, log)
    try {
        if (stdin != null) proc.outputStream.use { it.write(stdin.toByteArray()) } else proc.outputStream.close()
        if (!proc.waitFor(waitMs, TimeUnit.MILLISECONDS)) error("Timeout: ${cmd.take(3)}")
    } catch (t: Throwable) { throw t.also { runCatching { killTree(proc) }.onFailure { e -> anyReapFailed.set(true).also { t.addSuppressed(e) } } } }
    return (proc.exitValue() to Files.readString(log)).also { (rc, out) -> check(!expectZero || rc == 0) { "Failed rc=$rc: ${cmd.take(3)}\n${out.takeLast(500)}" } }
}
internal fun killTree(proc: Process?, graceMs: Long = 5_000L, forceMs: Long = 3_000L) {
    val root = proc?.toHandle() ?: return
    fun collect(prev: Set<ProcessHandle>) = (prev + root.descendants().toList() + root).toCollection(LinkedHashSet())
    fun awaitAll(hs: Collection<ProcessHandle>, ms: Long) = (System.nanoTime() + maxOf(0L, ms) * 1_000_000L).let { end -> for (h in hs) if (h.isAlive) (end - System.nanoTime()).takeIf { it > 0L }?.let { runCatching { h.onExit().get(it, TimeUnit.NANOSECONDS) } } }
    runCatching {
        val hs = collect(emptySet()).also { if (it.none(ProcessHandle::isAlive)) return }
        hs.forEach(ProcessHandle::destroy).also { awaitAll(hs, graceMs) }
        val live = collect(hs).filter(ProcessHandle::isAlive).also { l -> if (l.isNotEmpty()) l.forEach(ProcessHandle::destroyForcibly).also { awaitAll(l, forceMs) } }
        collect(hs + live).filter(ProcessHandle::isAlive).let { check(it.isEmpty()) { "Process tree still alive: ${it.map(ProcessHandle::pid)}" } }
    }.onFailure { anyReapFailed.set(true) }.getOrThrow()
}
internal fun mk0700(p: Path): Path = Files.createDirectories(p).also { Files.setPosixFilePermissions(it, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")) }
internal fun rmTree(root: Path) = (if (Files.exists(root)) Files.walk(root).use { s -> s.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } else Unit).also { check(!Files.exists(root)) { "Root residue: $root" } }
public fun main(): Unit {
    val (hardDeadline, deadline) = anyReapFailed.set(false).let { Instant.now().plusSeconds(300) }.let { it to it.minusSeconds(20) }
    val (pg, redis) = parseLocalPgUrl(envReq("PG_URL")) to parseLocalRedisUrl(envReq("REDIS_URL"), System.getenv("REDIS_PASSWORD"))
    val (maint, app, ro) = Triple(envReq("PG_MAINT_USER"), envReq("PG_APP_USER"), envReq("PG_RO_USER")).also { validateRoles(it.first, it.second, it.third) }
    val (maintPass, appPass, roPass) = Triple(envReq("PG_MAINT_PASSWORD"), envReq("PG_APP_PASSWORD"), envReq("PG_RO_PASSWORD"))
    val (jar, nativeCli) = Path.of(envReq("KODEX_BACKEND_JAR")).toAbsolutePath().normalize().also { require(Files.isRegularFile(it)) } to Path.of(envReq("KODEX_NATIVE_CLI")).toAbsolutePath().normalize().also { require(Files.isExecutable(it)) }
    val (javaBin, psqlBin, pathEnv) = Triple(envOpt("KODEX_JAVA_BIN", "java"), envOpt("KODEX_PSQL_BIN", "psql"), envOpt("PATH", "/usr/local/bin:/usr/bin:/bin"))
    val (runId, schema) = randHex(8).let { it to "e2e_$it" }
    val root = mk0700(mk0700(Path.of(envOpt("KODEX_WORK_ROOT", "${System.getProperty("user.home")}/.cache/kodex-it")).also(::checkNotUnderTmp)).resolve("run-$runId"))
    val d = listOf("logs", "tmp", "install", "work", "jvm-home").associateWith { mk0700(root.resolve(it)) }
    val (logs, tmp, jvmHome) = Triple(d.getValue("logs"), d.getValue("tmp"), d.getValue("jvm-home"))
    val samples = Path.of("scripts/smoke/samples/rmf38_private_table").toAbsolutePath().normalize()
    val st = RunState()
    fun <T> withPg(lim: Instant = deadline, maxSec: Long = 30, fn: (Connection) -> T): T = remSec(lim, maxSec).let { sec -> DriverManager.setLoginTimeout(sec).let { DriverManager.getConnection(pg.jdbcUrl, java.util.Properties().apply { putAll(mapOf("user" to maint, "password" to maintPass, "loginTimeout" to "$sec", "connectTimeout" to "$sec", "socketTimeout" to "$sec")) }).use(fn) } }
    fun Connection.q(sql: String, lim: Instant = deadline, maxSec: Long = 30) = createStatement().use { stmt -> stmt.apply { queryTimeout = remSec(lim, maxSec) }.executeQuery(sql).use { rs -> buildList { while (rs.next()) add((1..rs.metaData.columnCount).map { rs.getString(it).orEmpty() }) } } }
    fun Connection.exec(sql: String, lim: Instant = deadline, maxSec: Long = 30) = createStatement().use { it.apply { queryTimeout = remSec(lim, maxSec) }.execute(sql) }
    fun <T> withRedis(lim: Instant = deadline, maxSec: Long = 15, fn: (StatefulRedisConnection<String, String>) -> T): T {
        val dur = Duration.ofMillis(remMs(lim, maxSec * 1000L))
        val uri = RedisURI.create(redis.uri).also { it.timeout = dur }.also { u -> redis.password?.let { pw -> u.credentialsProvider = StaticCredentialsProvider(redis.user, pw.toCharArray()) } }
        val rc = RedisClient.create(uri).apply { setOptions(ClientOptions.builder().autoReconnect(false).socketOptions(SocketOptions.builder().connectTimeout(dur).build()).timeoutOptions(TimeoutOptions.enabled(dur)).build()) }
        return try { rc.connect().use { c -> c.setTimeout(dur).let { fn(c) } } } finally { rc.shutdown(Duration.ZERO, minOf(Duration.ofSeconds(2), dur)) } }
    fun pgEnv(user: String, pass: String, extra: Map<String, String> = emptyMap()) = mapOf("HOME" to "$jvmHome", "TMPDIR" to "$tmp", "PATH" to pathEnv, "KODEX_PG_HOST" to pg.host, "KODEX_PG_PORT" to "${pg.port}", "KODEX_PG_DATABASE" to pg.db, "KODEX_PG_SCHEMA" to schema, "KODEX_PG_SSL_MODE" to "disable", "KODEX_PG_USER" to user, "KODEX_PG_PASSWORD" to pass) + extra
    fun jvmCmd(vararg args: String) = listOf(javaBin, "-Duser.home=$jvmHome", "-Djava.io.tmpdir=$tmp", "-jar", "$jar") + args
    fun runPsql(tag: String, guard: String, file: Path, extra: Map<String, String> = emptyMap()) = runExec(listOf(psqlBin, "-X", "-qAt", "-v", "ON_ERROR_STOP=1", "-c", guard, "-v", "expected_db=${pg.db}", "-v", "target_schema=$schema", "-v", "app_role=$app", "-v", "read_only_role=$ro", "-v", "expected_source_version=33", "-f", "$file"), mapOf("HOME" to "$jvmHome", "TMPDIR" to "$tmp", "PATH" to pathEnv, "PGHOST" to pg.host, "PGPORT" to "${pg.port}", "PGDATABASE" to pg.db, "PGUSER" to maint, "PGPASSWORD" to maintPass, "PGSSLMODE" to "disable") + extra, root, logs.resolve("psql-$tag.log"), deadline, 60)
    try {
        withRedis { c ->
            val r = c.sync()
            val rid = Regex("(?m)^run_id:(\\S+)").find(r.info("server"))?.groupValues?.get(1) ?: error("Missing Redis run_id")
            check(r.dbsize() == 0L && r.info("keyspace").let { "# Keyspace" in it && redisKeyspaceDbs(it).isEmpty() }) { "Redis must start exclusively empty" }
            check(r.set("it:layer1:lock", runId, SetArgs.Builder.nx().ex(360)) == "OK") { "Redis exclusive lock busy" }
            st.redisRunId = rid.also { st.redisLocked = true } }
        val (sysId, dbOid, schemaOid) = withPg { c ->
            val meta = c.q("SELECT current_setting('server_version_num')::int, pg_is_in_recovery(), current_database(), current_user, (SELECT system_identifier FROM pg_control_system()), (SELECT oid FROM pg_database WHERE datname = current_database())").single()
            check(meta[0].toInt() >= 170000 && meta[1] == "f" && meta[2] == pg.db && meta[3] == maint) { "PG17 primary/role check failed: $meta" }
            c.exec("CREATE SCHEMA \"$schema\" AUTHORIZATION \"$maint\"")
            Triple(meta[4], meta[5].toLong(), c.q("SELECT oid FROM pg_namespace WHERE nspname = '$schema' AND pg_get_userbyid(nspowner) = '$maint'").single()[0].toLong()).also { st.pgId = it } }
        runExec(jvmCmd("migrate", "--pg-app-role", app, "--pg-ro-user", ro), pgEnv(maint, maintPass), root, logs.resolve("migrate.log"), deadline, 60)
        val (t1, t2) = mkTenant(mk0700(root.resolve("t1")), tmp, pathEnv, "smoket1_${runId.take(6)}", "KdxPass1!${randHex(6)}") to mkTenant(mk0700(root.resolve("t2")), tmp, pathEnv, "smoket2_${runId.take(6)}", "KdxPass2!${randHex(6)}")
        for ((idx, t) in listOf(t1, t2).withIndex()) runExec(jvmCmd("user", "init", "--tenant-name", "SmokeT${idx + 1}", "--username", t.user, "--display-name", "Smoke ${idx + 1}", "--password-stdin"), pgEnv(app, appPass), root, logs.resolve("init-${idx + 1}.log"), deadline, 30, stdin = "${t.pass}\n")
        val (stubKey, liveStub) = "sk-smoke-${randHex(8)}".let { k -> k to ResponsesStub(k).also { st.stub = it } }
        val (priorMarker, t1Mark, t2Mark) = Triple("PRIOR_${randHex(6)}", "T1_${randHex(6)}", "T2_${randHex(6)}")
        val seedSql = Files.readString(samples.resolve("seed_prior_snapshot.sql")).replace("__RUN_ID_SHORT__", runId.take(12)).replace("__PRIOR_MARKER__", priorMarker).replace("__T1_CONTRAST__", t1Mark).replace("__T2_CONTRAST__", t2Mark).replace("__STUB_BASE_URL__", liveStub.baseUrl("slot-a")).replace("__STUB_API_KEY__", stubKey).replace("__TENANT1_USER__", t1.user).replace("__TENANT2_USER__", t2.user).also { check("__" !in it) { "Unsubstituted placeholder in seed_prior_snapshot.sql" } }
        runPsql("seed", "DO \$\$ BEGIN IF current_schema() <> '$schema' OR to_regclass('users') IS DISTINCT FROM to_regclass('$schema.users') THEN RAISE EXCEPTION 'seed search_path mismatch'; END IF; END \$\$;", Files.writeString(tmp.resolve("seed.sql"), seedSql), mapOf("PGOPTIONS" to "-c search_path=$schema,pg_catalog"))
        val idGuard = "DO \$\$ BEGIN IF pg_is_in_recovery() OR (SELECT system_identifier::text FROM pg_control_system()) <> '$sysId' OR (SELECT oid FROM pg_database WHERE datname = current_database()) <> $dbOid::oid OR current_database() <> '${pg.db}' OR session_user <> '$maint' OR current_user <> '$maint' OR NOT EXISTS (SELECT 1 FROM pg_namespace WHERE oid = $schemaOid::oid AND nspname = '$schema' AND pg_get_userbyid(nspowner) = '$maint') THEN RAISE EXCEPTION 'pg identity guard failed'; END IF; END \$\$;"
        fun snap() = withPg { c -> Triple(
            c.q("SELECT relkind::text || ':' || relname FROM pg_catalog.pg_class WHERE relnamespace = $schemaOid UNION ALL SELECT 'f:' || proname || '(' || pg_catalog.pg_get_function_identity_arguments(oid) || ')' FROM pg_catalog.pg_proc WHERE pronamespace = $schemaOid UNION ALL SELECT 't:' || c.relname || '.' || t.tgname FROM pg_catalog.pg_trigger t JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid WHERE c.relnamespace = $schemaOid AND NOT t.tgisinternal ORDER BY 1"),
            c.q("SELECT count(*)::text, COALESCE(pg_catalog.md5(string_agg((agent_id, parent_agent_id, session_type, name, tenant_id, owner_user_id, revert_clock, turn_clock, turn_open, cwd_environment, cwd_path, provider_config::text, catalog_frontier)::text, chr(10) ORDER BY agent_id)), '') FROM \"$schema\".agents").single(),
            c.q("SELECT count(*)::text, COALESCE(pg_catalog.md5(string_agg((id, agent_id, commit_index, part_index, commit_type, payload::text, source_event_id)::text, chr(10) ORDER BY agent_id, commit_index, part_index, id)), '') FROM \"$schema\".agent_commits").single()) }
        val baseSnap = snap().also { check(it.second[0].toLong() > 0L && it.third[0].toLong() > 0L) { "Seed rows missing" } }
        runPsql("expand1", idGuard, samples.resolve("expand.sql"))
        runPsql("rollback-expand", idGuard, samples.resolve("rollback-expand.sql"))
        check(baseSnap == snap()) { "Post rollback-expand state mismatch" }
        runPsql("expand2", idGuard, samples.resolve("expand.sql"))
        val serveArgs = jvmCmd("serve", "--role", "all", "--host", "127.0.0.1", "--port", "0", "--insecure-http", "--turn-key-prefix", "it:$runId:turn", "--command-admission-namespace", "it-$runId-cmd") + (System.getenv("KODEX_CLI_ASSETS_DIR")?.trim()?.takeIf(String::isNotEmpty)?.let { listOf("--cli-assets-dir", it) } ?: emptyList())
        val serveEnv = pgEnv(app, appPass, mapOf("KODEX_PG_RO_USER" to ro, "KODEX_PG_RO_PASSWORD" to roPass, "KODEX_REDIS_URI" to redis.uri, "KODEX_OPENAI_WS_V2" to "false") + (redis.password?.let { mapOf("KODEX_REDIS_PASSWORD" to it) } ?: emptyMap()))
        val srv = startProc(serveArgs, serveEnv, root, logs.resolve("backend.log")).also { st.backend = it }
        val baseUrl = "http://127.0.0.1:${poll(deadline, 30, 100) { Files.readString(logs.resolve("backend.log")).also { check(srv.isAlive) { "Backend exited: ${it.takeLast(400)}" } }.let { Regex("listening on http://127\\.0\\.0\\.1:(\\d+)").find(it)?.groupValues?.get(1)?.toInt() } }}"
        HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofMillis(remMs(deadline, 5_000L))).build().use { http -> poll(deadline, 30) { Duration.ofMillis(remMs(deadline, 5_000L)).let { t -> runCatching { http.send(HttpRequest.newBuilder(URI.create("$baseUrl/readyz")).timeout(t).GET().build(), HttpResponse.BodyHandlers.ofString()) }.getOrNull()?.takeIf { it.statusCode() == 200 }?.let { Json.parseToJsonElement(it.body()).jsonObject }?.takeIf { it["status"]?.jsonPrimitive?.contentOrNull == "ready" && it["postgres"]?.jsonPrimitive?.booleanOrNull == true && it["redis"]?.jsonPrimitive?.booleanOrNull == true } } } }
        val runCtx = RunCtx(root, logs, d.getValue("install"), d.getValue("work"), deadline, baseUrl, liveStub, stubKey, t1, t2, runId.take(12), priorMarker, t1Mark, t2Mark, kodex = nativeCli).also { st.ctx = it }
        val priorAgentId = runJourney(runCtx)
        runPsql("contract", idGuard, samples.resolve("contract.sql"))
        runExec(jvmCmd("migrate", "--verify-only", "--pg-pool-max-size", "2", "--pg-app-role", app, "--pg-ro-user", ro), pgEnv(maint, maintPass), root, logs.resolve("verify-only.log"), deadline, 60)
        verifyPostContract(runCtx, priorAgentId)
    } catch (t: Throwable) { st.primary = t } finally {
        fun clean(fn: () -> Unit) = try { fn() } catch (t: Throwable) { st.cleanErrs.add(t) }
        val longReaped = listOf(st.ctx?.daemon, st.backend).map { p -> runCatching { maxOf(1_000L, Duration.between(Instant.now(), hardDeadline).toMillis()).let { left -> killTree(p, minOf(5_000L, left / 2), minOf(3_000L, left / 3)) } }.onFailure(st.cleanErrs::add).isSuccess }.all { it }
        clean { st.stub?.close() }
        if (!canCleanAfterReap(anyReapFailed.get(), longReaped)) st.cleanErrs.add(IllegalStateException("Aborted Redis/PG/dir cleanup: process tree reap failed")) else {
            if (st.redisLocked) st.redisRunId?.let { rid -> clean { withRedis(hardDeadline, 10) { c ->
                val r = c.sync()
                fun <T> rd(op: () -> T): T = c.setTimeout(Duration.ofMillis(remMs(hardDeadline, 10_000L))).let { op() }
                val runOk = Regex("(?m)^run_id:(\\S+)").find(rd { r.info("server") })?.groupValues?.get(1) == rid
                check(canCleanRedis(st.redisLocked, runOk, rd { r.get("it:layer1:lock") } == runId, rd { r.info("keyspace") })) { "Redis identity/lock/keyspace drifted" }
                var cur: ScanCursor = ScanCursor.INITIAL
                while (!cur.isFinished) cur = rd { r.scan(cur, ScanArgs.Builder.limit(500)) }.also { s -> s.keys.filter { it != "it:layer1:lock" }.takeIf(List<String>::isNotEmpty)?.let { ks -> rd { r.unlink(*ks.toTypedArray()) } } }
                check(rd { r.dbsize() } == 1L && rd { r.eval<Long>("if redis.call('get',KEYS[1])==ARGV[1] then return redis.call('del',KEYS[1]) else return 0 end", ScriptOutputType.INTEGER, arrayOf("it:layer1:lock"), runId) } == 1L && rd { r.dbsize() } == 0L && rd { r.info("keyspace") }.let { "# Keyspace" in it && redisKeyspaceDbs(it).isEmpty() }) { "Redis residue" } } } }
            st.pgId?.let { (sysId, dbOid, sOid) -> clean { withPg(hardDeadline) { c ->
                val v = c.q("SELECT (SELECT system_identifier FROM pg_control_system()), (SELECT oid FROM pg_database WHERE datname = current_database()), (SELECT oid FROM pg_namespace WHERE nspname = '$schema' AND pg_get_userbyid(nspowner) = '$maint'), pg_is_in_recovery(), current_database(), current_user", hardDeadline).single()
                check(v[0] == sysId && v[1].toLongOrNull() == dbOid && v[2].toLongOrNull() == sOid && v[3] == "f" && v[4] == "kodex_test" && v[5] == maint) { "PG identity drifted" }
                c.exec("DROP SCHEMA \"$schema\" CASCADE", hardDeadline).also { check(c.q("SELECT oid FROM pg_namespace WHERE nspname = '$schema'", hardDeadline).isEmpty()) { "PG schema residue" } } } } }
            clean { rmTree(root) } }
        (st.primary?.also { p -> st.cleanErrs.forEach(p::addSuppressed) } ?: st.cleanErrs.firstOrNull()?.let { f -> IllegalStateException("Layer1 cleanup failed", f).apply { st.cleanErrs.drop(1).forEach(::addSuppressed) } })?.let { throw it }
    }
}
