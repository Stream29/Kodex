"""Stopped-writer operations for watch-v11.py. All working files stay in its private window."""

import hashlib
import json
import os
import plistlib
from pathlib import Path
from functools import lru_cache
import re
import runpy
import shutil
import subprocess as sp
import sys
import tempfile
import time
import zipfile
from contextlib import contextmanager
from urllib.parse import unquote, urlsplit


HERE = Path(__file__).resolve().parent
WATCH = runpy.run_path(str(HERE / "watch-v11.py"))
digest = WATCH["digest"]
EXPORTER = WATCH["EXPORTER"]
WINDOW = Path.cwd()
FREEZE = os.environ["FREEZE_ID"]
SITE = Path(os.environ["KODEX_SITE"])
raw = SITE.read_bytes()
if SITE.stat().st_mode & 0o077 or hashlib.sha256(raw).hexdigest() != os.environ["SITE_SHA256"]:
    raise SystemExit("Site input must be private and unchanged")
config = json.loads(raw)
schema = config["schema"]
ident = '"' + schema.replace('"', '""') + '"'
db = config["database"]
pg = dict(os.environ, PGHOST=config["host"], PGPORT=str(config["port"]),
          PGDATABASE=db, PGUSER=config["owner"], PGPASSFILE=config["passfile"],
          PGCONNECT_TIMEOUT="8", PGOPTIONS="-c statement_timeout=0")
admin = dict(pg, PGDATABASE=config["maintenance_db"], PGUSER=config["maintenance_user"],
             PGPASSFILE=config["maintenance_passfile"])
redis = urlsplit(config["redis_url"])
prefix = config["turn_prefix"]
terminal = config["terminal_prefix"]
redis_db = int(redis.path.lstrip("/") or "0")
scope = [config["host"], config["port"], db, schema, redis.hostname, redis.port or 6379,
         redis_db, prefix, terminal]
psql = ["psql", "-XwqAt", "-v", "ON_ERROR_STOP=1"]
V9_TURN_ADMISSION_MAX_MS = 86_400_000
V9_FRONTEND_NONCE_MAX_MS = 135_001


@lru_cache(maxsize=1)
def redis_auditor():
    return runpy.run_path(str(EXPORTER))["Resp2Client"]


def require(ok, what):
    if not ok:
        raise RuntimeError(what)


def sql(statement, env=pg):
    return sp.check_output(psql, env=env, text=True, input=(
        f"SET search_path TO {ident},pg_catalog;\n{statement}\n")).strip()


def version(env=pg):
    return int(sql("SELECT version FROM schema_version WHERE singleton;", env))


def write(name, value):
    Path(name).write_text(json.dumps(value, sort_keys=True) + "\n")


def read(name):
    return json.loads(Path(name).read_text())


def export(check=False):
    args = ["--schema", schema, "--redis-turn-prefix", prefix, "--redis-terminal-prefix", terminal,
            "--default-timezone", config["zone"]]
    if check:
        args.append("--check-only")
    else:
        args.extend(["--manifest-json", "manifest.json", "--staging-sql", "staging.sql"])
    if config.get("audited_undelivered_outbox_ids"):
        args.extend(["--audited-undelivered-outbox-ids", config["audited_undelivered_outbox_ids"]])
    if config.get("audited_monotonic_clock") is True:
        args.append("--audited-monotonic-clock")
    for schedule in config.get("schedule_zones", []):
        args.extend(["--schedule-zone", schedule])
    return sp.run([sys.executable, str(EXPORTER), *args],
                  env=dict(pg, KODEX_MIGRATION_REDIS_URL=config["redis_url"])).returncode


def drain_directory():
    python, verifier, directory, generation = config["verify_drained"]
    directory = Path(directory)
    require(Path(python).is_absolute() and Path(verifier).is_absolute()
            and Path(verifier).is_file() and directory.is_absolute()
            and directory.is_dir() and not directory.is_symlink()
            and not directory.stat().st_mode & 0o077, "Expected a private JVM drain directory")
    for token in (generation, FREEZE):
        require(len(token) == 32 and all(c in "0123456789abcdef" for c in token),
                "Invalid JVM generation or freeze ID")
    instance = directory / "instance"
    require(instance.is_file() and not instance.is_symlink(), "Missing JVM instance file")
    unit = WATCH["DOMAIN"] + "/" + os.environ["WRITER_LABEL"]
    details = sp.check_output([WATCH["LAUNCHCTL"], "print", unit])
    pids = [line.split()[-1] for line in details.splitlines() if line.startswith(b"\tpid = ")]
    require(len(pids) == 1 and pids[0].isdigit() and int(pids[0]) > 0,
            "No unique running launchd writer PID")
    require(instance.read_bytes() == generation.encode("ascii") + b" " + pids[0] + b"\n",
            "JVM instance does not match the pinned generation and launchd writer PID")
    return directory


def request_drain():
    directory = drain_directory()
    # Publish complete bytes without replacing a prior request, even on a race.
    with tempfile.NamedTemporaryFile(dir=directory, prefix=".request-", delete=False) as out:
        tmp = Path(out.name)
        try:
            out.write(FREEZE.encode("ascii"))
            out.flush()
            os.fsync(out.fileno())
            os.link(tmp, directory / "request")
        finally:
            tmp.unlink()


def drain():
    # A live sample is an estimate, never the admission fence. Do not take the
    # site offline when that estimate alone cannot fit this window.
    state = h2_redis_state()
    print("v9 H2 estimates before ingress close (count/max ms):", state, flush=True)
    check_h2_budget(state)
    # Keep the actual site ingress fence in place even on failure. No automatic reopen.
    sp.run(config["close_ingress"], check=True)
    sp.run(config["verify_closed"], check=True)
    Path("gate-closed").write_text(FREEZE)
    with sp.Popen(psql, env=pg, text=True, stdin=sp.PIPE, stdout=sp.PIPE) as lock:
        try:
            lock.stdin.write(f"BEGIN; LOCK TABLE {ident}.schedules IN EXCLUSIVE MODE; SELECT 1;\n")
            lock.stdin.flush()
            require(lock.stdout.readline().strip() == "1", "Could not fence schedule claims")
            while True:
                state = h2_redis_state()
                check_h2_budget(state)
                result = export(check=True)
                if result == 0 and h2_empty(state) and h2_due_outbox_empty():
                    break
                if result not in (0, 2):
                    raise sp.CalledProcessError(result, "export")
                time.sleep(2 if result == 2 or state["controls"] else 10)
            require(lock.poll() is None, "Lost schedule fence")
            # Store quiescence cannot establish that a v9 JVM has no dispatch
            # or unfinished file transfers. Probe the site while it is alive.
            request_drain()
            sp.run(config["verify_drained"], check=True)
            sp.run(config["verify_closed"], check=True)
            require(export(check=True) == 0 and h2_due_outbox_empty(), "New obligation during external drain probe")
            require(h2_empty(h2_redis_state()), "H2 controls or old admission state appeared during drain")
            drain_directory()  # The acknowledgement cannot survive a writer restart.
            Path("gate-drain").write_text(FREEZE)
            Path("drained").touch()
            while not Path("fenced").exists():
                require(lock.poll() is None, "Lost schedule fence")
                time.sleep(0.2)
            lock.stdin.write("SELECT 1; ROLLBACK;\n")
            lock.stdin.flush()
            require(lock.stdout.readline().strip() == "1", "Lost schedule transaction")
        finally:
            lock.stdin.close()


def redis_cli(*cmd, sock=None):
    args = ["redis-cli", "--raw", "-n", str(redis_db)]
    env = dict(os.environ)
    env.pop("REDISCLI_AUTH", None)
    if sock:
        args.extend(["-s", str(sock)])
    else:
        args.extend(["-h", redis.hostname, "-p", str(redis.port or 6379)])
        if redis.scheme == "rediss":
            args.append("--tls")
        if redis.username:
            args.extend(["--user", unquote(redis.username)])
        if redis.password:
            env["REDISCLI_AUTH"] = unquote(redis.password)
    return sp.check_output([*args, *cmd], env=env)


def controls(sock=None):
    result = {}
    for key in sorted(set(redis_cli("--scan", "--pattern", prefix + ":{*}:controls", sock=sock).splitlines())):
        # Length-delimited entries preserve order even for escaped text and embedded newlines.
        payload = redis_cli("--json", "LRANGE", key.decode(), "0", "-1", sock=sock)
        values = json.loads(payload)
        require(isinstance(values, list), "Invalid controls list")
        result[key.decode()] = hashlib.sha256(payload).hexdigest()
    return result


def h2_site():
    # Both stores are shared by the old writers. The site's old namespace is
    # observed from their launch configuration, not inferred from v11 owners.
    namespace = config["old_command_admission_namespace"]
    reserve = config["h2_cutover_reserve_seconds"]
    require(config["old_version"] == "0.14.4" and
            isinstance(namespace, str) and re.fullmatch(r"[A-Za-z0-9_-]{1,64}", namespace)
            and type(reserve) is int and reserve > 0,
            "Expected pinned 0.14.4 writer namespace and positive H2 cutover reserve")
    require(prefix and prefix == prefix.rstrip(":") and not any(c in prefix for c in "\\*?[]"),
            "TurnStore prefix must be the normalized, literal v9 prefix")
    return namespace, reserve


def h2_redis_state():
    namespace, _ = h2_site()
    state = dict(controls=0, client=[0, 0], legacy=[0, 0], nonce=[0, 0])
    admission = re.compile(re.escape(prefix) + r":\{[1-9][0-9]*\}:admission:(.+)", re.DOTALL)
    nonce_prefix = f"kodex:frontend-command-admission:v1:{namespace}:"
    # Reuse the migration auditor's RESP reader: do not log Redis key names,
    # parse line-separated keys, or retrieve payloads/fingerprint values.
    resp = redis_auditor()
    with resp(config["redis_url"]) as client:
        for key in client.scan_keys(prefix + ":{*}:controls"):
            size = client.command("LLEN", key)
            require(type(size) is int and size >= 0, "Could not count old controls")
            state["controls"] += size

        def count(key, domain, maximum):
            ttl = client.command("PTTL", key)
            if ttl == -2:  # It expired between SCAN and PTTL.
                return
            require(type(ttl) is int and 0 <= ttl <= maximum,
                    f"Unexpected expiry in v9 {domain} admission domain")
            state[domain][0] += 1
            state[domain][1] = max(state[domain][1], ttl)

        for key in client.scan_keys(prefix + ":{*}:admission:*"):
            match = admission.fullmatch(key)
            require(match is not None, "Unrecognized v9 TurnStore admission key")
            command = match[1]
            if command.startswith("system:"):
                continue  # Stable event/recovery payloads never encode a reconfiguration.
            count(key, "client" if command.startswith("client:") else "legacy", V9_TURN_ADMISSION_MAX_MS)
        for key in client.scan_keys(nonce_prefix + "*"):
            if re.fullmatch(r"[0-9a-f]{64}", key[len(nonce_prefix):]):
                count(key, "nonce", V9_FRONTEND_NONCE_MAX_MS)
    return state


def h2_empty(state):
    return not any((state["controls"], *(state[domain][0] for domain in ("client", "legacy", "nonce"))))


def h2_due_outbox_empty():
    # The exporter classifies immediate work regardless of its deadline and
    # audits each future timeout. This additional check is stricter than its
    # generic migration allowance for independently audited undelivered rows.
    result = sql("SELECT NOT EXISTS (SELECT FROM pg_wakeup_outbox WHERE deliver_after <= statement_timestamp());")
    require(result in ("t", "f"), "Unknown old outbox drain state")
    return result == "t"


def check_h2_budget(state):
    _, reserve = h2_site()
    remaining = float(os.environ["KODEX_MAINTENANCE_DEADLINE"]) - time.monotonic()
    max_ttl_s = max(state[domain][1] for domain in ("client", "legacy", "nonce")) / 1000
    require(remaining > reserve + max_ttl_s,
            f"v9 admission TTL cannot fit maintenance deadline (count/max ms): {state}")


def catalog(env=pg):
    # Include owned sequences, views, effective schema owner and per-object ACLs.
    return json.loads(sql("""
        SELECT json_build_object(
          'schema', (SELECT json_build_array(pg_get_userbyid(nspowner),
                            coalesce(nspacl,acldefault('n',nspowner))::text)
                     FROM pg_namespace WHERE nspname=current_schema()),
          'acl', (SELECT json_object_agg(relname,json_build_array(pg_get_userbyid(relowner),
                    coalesce(relacl,acldefault(CASE WHEN relkind='S' THEN 's'::"char" ELSE 'r'::"char" END,
                                               relowner))::text))
                  FROM pg_class WHERE relnamespace=current_schema()::regnamespace AND relkind IN ('r','S','v')),
          'counts', (SELECT json_object_agg(tablename,
             (xpath('/row/n/text()',query_to_xml(format('SELECT count(*) AS n FROM %I.%I',
                 schemaname,tablename),false,true,'')))[1]::text)
             FROM pg_tables WHERE schemaname=current_schema()),
          'sequences', (SELECT json_object_agg(sequencename,last_value)
                        FROM pg_sequences WHERE schemaname=current_schema()),
          'watermark', (SELECT md5(string_agg(row(agent_id,turn_clock,cache_nonce)::text,',' ORDER BY agent_id))
                        FROM agents));
    """, env))


def exclusive():
    sp.run(config["verify_closed"], check=True)
    require(sql("""SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()
                   AND backend_type='client backend' AND pid<>pg_backend_pid();""") == "0",
            "Other clients still connected to the application database")


def frozen():
    exclusive()
    require(version() == 9, "Unexpected source version")
    require(export(check=True) == 0 and h2_due_outbox_empty(), "Undrained PG or Redis obligations")
    require(h2_empty(h2_redis_state()), "Frozen H2 controls or old admission state remain")


def backup():
    frozen()
    before = catalog()
    fifo = controls()
    sp.run(["pg_dump", "-w", "-Fc", "--strict-names", "--schema", ident, "-f", "pg.dump"], env=pg, check=True)
    redis_cli("--rdb", str(WINDOW / "redis.rdb"))
    shutil.copyfile(config["old_jar"], "old.jar")
    require(digest(Path("old.jar")) == config["old_sha256"], "Old binary mismatch")
    require(before == catalog() and fifo == controls(), "Freeze drift during backup")
    write("pair.json", {"freeze": FREEZE, "scope": scope, "source_version": 9,
                        "catalog": before, "controls": fifo,
                        **{f: digest(Path(f)) for f in ("pg.dump", "redis.rdb", "old.jar")}})


def restore_archive(name):
    args = ["pg_restore", "-w", "-e", "-1", "-d", name]
    if schema == "public":
        # PG17 dumps CREATE SCHEMA public but ACLs are deltas against template0.
        # Retain that schema (including default USAGE) and replay all ACL entries.
        listing = sp.check_output(["pg_restore", "--list", "pg.dump"], text=True)
        keep = []
        for entry in listing.splitlines():
            fields = entry.split()
            if fields[3:6] != ["SCHEMA", "-", "public"]:
                keep.append(entry)
        Path("restore.list").write_text("\n".join(keep) + "\n")
        args.extend(["--use-list", "restore.list"])
    sp.run([*args, "pg.dump"], env=admin, check=True)


@contextmanager
def restored_pg(pair):
    name = "kodex_restore_" + FREEZE
    env = dict(pg, PGDATABASE=name)
    source_owner = sql("SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname=current_database();")
    sp.run(["createdb", "-w", "--maintenance-db", admin["PGDATABASE"], "-T", "template0",
            "-O", source_owner, name], env=admin, check=True)
    try:
        restore_archive(name)
        require(version(env) == 9 and catalog(env) == pair["catalog"], "Restored PostgreSQL mismatch")
        yield name
    finally:
        sp.run(["dropdb", "-w", "--maintenance-db", admin["PGDATABASE"], "--if-exists", name],
               env=admin, check=True)


@contextmanager
def restored_redis(pair):
    # Never expose or load an existing appendonlydir while importing the RDB.
    with tempfile.TemporaryDirectory(prefix="restore-", dir="/tmp") as tmp:
        folder = Path(tmp)
        sock = folder / "redis.sock"
        snapshot = folder / "restore.rdb"
        shutil.copyfile("redis.rdb", snapshot)
        for restart in (False, True):
            if restart:
                snapshot.unlink()
            with sp.Popen(["redis-server", "--port", "0", "--unixsocket", str(sock),
                           "--dir", tmp, "--save", "", "--appendonly", "yes" if restart else "no",
                           "--dbfilename", snapshot.name]) as server:
                try:
                    while not sock.exists():
                        require(server.poll() is None, "Redis restore failed")
                        time.sleep(.1)
                    while redis_cli("PING", sock=sock).strip() != b"PONG":
                        require(server.poll() is None, "Redis unavailable")
                        time.sleep(.1)
                    require(controls(sock) == pair["controls"], "Redis FIFO mismatch")
                    if not restart:
                        require(redis_cli("CONFIG", "SET", "appendonly", "yes", sock=sock).strip() == b"OK",
                                "Could not enable AOF")
                        while True:
                            info = redis_cli("INFO", "persistence", sock=sock).splitlines()
                            if b"aof_rewrite_in_progress:0" in info and b"aof_rewrite_scheduled:0" in info:
                                require(b"aof_last_bgrewrite_status:ok" in info and b"aof_enabled:1" in info,
                                        "AOF rewrite failed")
                                break
                            time.sleep(.1)
                finally:
                    server.terminate()
        require((folder / "appendonlydir/appendonly.aof.manifest").is_file(), "No durable AOF")
        yield folder / "appendonlydir"


def checkpoint(phase, expected):
    pair = read("pair.json")
    require(pair["scope"] == scope and pair["freeze"] == FREEZE, "Wrong backup pair")
    if expected == 9:
        with restored_pg(pair), restored_redis(pair):
            print("Restored catalog and FIFO verified after AOF restart")
    else:
        summary = read("manifest.json")["summary"]
        checks = json.loads(sql("""
            SELECT json_build_array(
              (SELECT count(*) FROM agents),
              (SELECT count(*) FROM agents WHERE stopped_through<>turn_clock OR active_lease_id IS NOT NULL
                                                 OR completion_epoch<>0),
              (SELECT count(*) FROM scheduled_jobs WHERE kind='schedule.fire'),
              (SELECT count(*) FROM event_awaits),
              (SELECT count(*) FROM event_interests WHERE owner_agent_id IS NOT NULL
                                                   AND event_id LIKE 'schedule:%:fired:1'),
              (SELECT count(*) FROM agent_commits WHERE source_event_id IS NOT NULL));
        """))
        require(checks == [summary["agents"], 0, summary["checked_schedules"],
                           len(read("manifest.json")["checked_waits"]),
                           summary["checked_schedules"], 0], "Manifest conservation failed")
        if expected == 11:
            require(sql("""SELECT count(*) FROM sessions s LEFT JOIN session_catalog_view v USING(root_agent_id)
                          LEFT JOIN agents a ON a.agent_id=s.root_agent_id
                          WHERE v.root_agent_id IS NULL OR a.agent_id IS NULL OR
                          (v.cwd_environment,v.cwd_path) IS DISTINCT FROM (a.cwd_environment,a.cwd_path);""") == "0",
                    "Directory mismatch")
    require(version() == expected and controls() == pair["controls"], "Version or Redis drift")
    write(phase + ".json", dict(freeze=FREEZE, version=expected, pair_sha256=digest(Path("pair.json"))))


def registered_devices(v11):
    # v9 has only JVM-local sessions. v11 adds a durable counter, which alone
    # does not establish that the handshake reached the owner-claim step.
    expected = WATCH["expected_devices"](config)
    counter = "next_connection_generation" if v11 else "NULL"
    rows = json.loads(sql(f"""
        SELECT coalesce(json_agg(json_build_array(environment_id,
            coalesce(nullif(btrim(custom_display_name), ''), display_name), {counter})), '[]')
        FROM cloud_environments WHERE revoked_at IS NULL;
    """))
    generations = {}
    for device, name in expected.items():
        matches = [(identity, value) for identity, label, value in rows if label == name]
        require(len(matches) == 1 and matches[0][0] == device, "Missing or ambiguous pinned environment")
        generations[device] = matches[0][1]
    return generations


def verify_connections():
    observed = read("backend-verified.json")
    v11 = observed["action"] == "activate"
    require(observed["freeze"] == FREEZE and version() == (11 if v11 else 9), "Wrong reconnect window")
    current = registered_devices(v11)
    if not v11:
        return  # A restarted v9 backend projects Online from its own live sessions.
    for device, generation in current.items():
        key = f'{config["command_admission_namespace"]}:env:owner:{device}'
        owner = json.loads(redis_cli("GET", key))
        require(generation > observed["generations"][device] and type(owner["generation"]) is int
                and owner["generation"] == generation and int(redis_cli("PTTL", key)) > 0,
                "No matching post-start owner lease")


def manifest(jar, release):
    with zipfile.ZipFile(jar) as archive:
        data = json.loads(archive.read("static/cli/manifest.json"))
        protocol = data["business_protocol"]
        require(archive.read("kodex-cloud-version.txt").decode().strip() == release and
                data["version"] == release and (protocol == release or
                (protocol.startswith(release + "-bw") and protocol[len(release) + 3:].isdigit())),
                "Release version or business protocol mismatch")
        core = data["targets"]["macos-arm64"]["core"]
        require(core["path"] == f"/downloads/cli/kodex-core-{release}-macos-arm64",
                "Unexpected launcher core path")
        require(len(core["sha256"]) == 64 and all(c in "0123456789abcdef" for c in core["sha256"])
                and type(core["size"]) is int and core["size"] > 0, "Invalid CLI core metadata")
        return data


def bootstrap(plist):
    sp.run([WATCH["LAUNCHCTL"], "bootstrap", WATCH["DOMAIN"], plist], check=True)


def verify_selected_core(launcher, env, core):
    # Ask the stable launcher which origin mapping it would use with these exact
    # options. A cached digest is only a selector: hash the executable itself.
    status = sp.check_output([launcher, "launcher", "status"], text=True, env=env)
    cache = Path(env["KODEX_CACHE_DIR"])
    fields = status.splitlines()
    for name, value in (("cache", str(cache)), ("backend_url", env["KODEX_BACKEND_URL"]),
                        ("core_sha256", core["sha256"])):
        require([s for s in fields if s.startswith(name + ":")] == [f"{name}: {value}"],
                "Launcher selection mismatch: " + name)
    image = cache / "bin" / core["sha256"] / "kodex-core"
    require(image.is_absolute() and image.resolve(strict=True) == cache.resolve(strict=True) / image.relative_to(cache)
            and image.is_file() and os.access(image, os.X_OK), "Unexpected launcher core path")
    before = image.stat()
    require(before.st_size == core["size"], "Raw CLI core size mismatch")
    sha = digest(image)
    after = image.stat()
    require(os.path.samestat(before, after) and before.st_mtime_ns == after.st_mtime_ns
            and after.st_size == core["size"] and sha == core["sha256"], "Raw CLI core SHA-256 mismatch")
    return dict(path=str(image), size=after.st_size, sha256=sha)


def update_core(launcher, env, expected):
    core = expected["targets"]["macos-arm64"]["core"]
    output = sp.check_output([launcher, "launcher", "update", "--backend-url", env["KODEX_BACKEND_URL"]],
                             text=True, env=env)
    require(output.split() == [expected["version"], core["sha256"]], "CLI core mismatch")
    return verify_selected_core(launcher, env, core)


def verify_backend(expected):
    while True:
        try:
            ready = WATCH["maintenance_json"](config, "/readyz")
            break
        except ConnectionRefusedError:
            time.sleep(1)
    require(ready["status"] == "ready" and ready["business_protocol"] == expected["business_protocol"] and
            all(ready[key] is True for key in ("postgres", "redis", "turn_wakeup_worker")), "Not ready")
    require(WATCH["maintenance_json"](config, "/downloads/cli/manifest.json") == expected,
            "Live manifest differs from pinned JAR")
    launcher = config["launcher"]
    env = WATCH["launcher_env"](config)
    # Only a new cache establishes that the gate actually serves the core.
    with tempfile.TemporaryDirectory(dir=WINDOW, prefix="download-") as empty:
        downloaded = update_core(launcher, dict(env, KODEX_CACHE_DIR=empty), expected)
    selected = update_core(launcher, env, expected)
    sp.run([launcher, "--help"], env=env, check=True, stdout=sp.DEVNULL)
    return dict(empty_cache_download=downloaded, service_cache=selected)


def recover(pair):
    # Preserve the failed schema under a quarantine name. Never replace an entire
    # database from a schema-only dump or replay the Redis server's prior AOF.
    with restored_pg(pair), restored_redis(pair) as rebuilt:
        directory = Path(config["redis_dir"]).resolve(strict=True)
        settings = json.loads(redis_cli("--json", "CONFIG", "GET", "dir", "appenddirname",
                                       "appendfilename", "appendonly", "dbfilename"))
        require(directory == Path(settings["dir"]).resolve() and settings["appendonly"] == "yes"
                and settings["appenddirname"] == "appendonlydir" and settings["appendfilename"] == "appendonly.aof",
                "Unexpected Redis storage layout")
        redis_plist = Path(config["redis_plist"])
        label = plistlib.loads(redis_plist.read_bytes())["Label"]
        require(label == config["redis_label"] and "/" not in label, "Redis label mismatch")
        quarantine = directory / ("pre-recovery-" + FREEZE)
        quarantine.mkdir(mode=0o700)
        shutil.copytree(rebuilt, quarantine / "new-aof")
        exclusive()
        sp.run([WATCH["LAUNCHCTL"], "bootout", "--wait", WATCH["DOMAIN"] + "/" + label], check=True)
        for name in ("appendonlydir", settings["dbfilename"]):
            require(Path(name).name == name and name not in ("", ".", ".."), "Invalid Redis filename")
            if (directory / name).exists():
                (directory / name).rename(quarantine / name)
        (quarantine / "new-aof").rename(directory / "appendonlydir")
        bootstrap(redis_plist)
        while True:
            try:
                if redis_cli("PING").strip() == b"PONG":
                    break
            except sp.CalledProcessError:
                pass
            time.sleep(.3)
        require(controls() == pair["controls"], "Recovered Redis controls mismatch")
        if version() != 9:
            # Preserve the failed schema and restore the template baseline for public.
            target = dict(admin, PGDATABASE=db)
            ddl = f'ALTER SCHEMA {ident} RENAME TO "held_{FREEZE}";'
            if schema == "public":
                ddl += "CREATE SCHEMA public AUTHORIZATION pg_database_owner; GRANT USAGE ON SCHEMA public TO PUBLIC;"
            sql(ddl, target)
            restore_archive(db)
        require(version() == 9 and catalog() == pair["catalog"], "Recovered v9 mismatch")


def activate(phase):
    require(not Path("writer-attempted").exists(), "A writer may already have started; no overwrite")
    exclusive()
    pair = read("pair.json")
    require(pair["scope"] == scope and pair["freeze"] == FREEZE, "Scope mismatch")
    rollback = phase == "recover"
    receipt = read("status.json")
    require(receipt["phase"] == phase and receipt["exit"] is None and receipt["freeze"] == FREEZE
            and receipt["pair_sha256"] == digest(Path("pair.json")), "No active handoff")
    for check, expected_version in (("restore", 9),) if rollback else (("restore", 9), ("10", 10), ("11", 11)):
        require(read(f"verify-{check}.json") == dict(freeze=FREEZE, version=expected_version,
                                                   pair_sha256=receipt["pair_sha256"]), "Wrong checkpoint")
    jar = Path("old.jar" if rollback else os.environ["KODEX_MIGRATION_CLASSPATH"])
    expected = manifest(jar, config["old_version" if rollback else "target_version"])
    live = Path(config["old_jar"])
    require(version() in ((9, 10, 11) if rollback else (11,)), "Unknown schema state")
    require(digest(live) in (config["old_sha256"], os.environ["TARGET_SHA256"]), "Unexpected installed JAR")
    if rollback:
        recover(pair)
    generations = registered_devices(not rollback)
    with tempfile.NamedTemporaryFile(dir=live.parent, delete=False) as dst:
        staged = Path(dst.name)
        with jar.open("rb") as src:
            shutil.copyfileobj(src, dst)
        dst.flush()
        os.fsync(dst.fileno())
    require(digest(staged) == (config["old_sha256"] if rollback else os.environ["TARGET_SHA256"]),
            "Staged JAR changed")
    exclusive()
    if not rollback:
        require(h2_empty(h2_redis_state()), "H2 controls or old admission state before new writer")
    staged.replace(live)
    # Startup itself may write, even with ingress closed. Persist the boundary
    # before launchctl can accept a request whose response might be lost.
    with Path("writer-attempted").open("x") as marker:
        marker.write(phase)
        marker.flush()
        os.fsync(marker.fileno())
    bootstrap(config["backend_plist"])
    cli = verify_backend(expected)
    WATCH["verify_upstream_mtls"](config)
    sp.run(config["verify_closed"], check=True)
    write("backend-verified.json", dict(freeze=FREEZE, action=phase, version=expected["version"],
                                       protocol=expected["business_protocol"], generations=generations,
                                       upstream_mtls_verified=True, cli=cli))
    Path("gate-restart-closed").write_text(FREEZE)


def main(phase):
    if phase == "preflight":
        print("v9 H2 estimates (count/max ms):", h2_redis_state(), flush=True)
        WATCH["validate_gate"](config)
        WATCH["upstream_tls"](config)
        WATCH["launcher_env"](config)  # Resolve only; no requests to a draining JVM.
        require(not os.path.lexists(drain_directory() / "request"), "Prior JVM drain request exists")
        for name in ("psql", "pg_dump", "pg_restore", "createdb", "dropdb", "redis-cli", "redis-server"):
            require(shutil.which(name), "Missing " + name)
        for name in ("close_ingress", "verify_closed", "verify_drained"):
            cmd = config[name]
            require(isinstance(cmd, list) and cmd and Path(cmd[0]).is_absolute()
                    and os.access(cmd[0], os.X_OK), "Missing ingress operation")
        require(sql("SHOW server_version_num;").startswith("17") and version() == 9, "Need PG17 v9")
        require(sql("SELECT current_schema();") == schema, "Unexpected schema")
        registered_devices(False)
        namespace = config["command_admission_namespace"]
        require(isinstance(namespace, str) and namespace and ":" not in namespace, "Missing owner namespace")
        for device in WATCH["expected_devices"](config):
            require(redis_cli("EXISTS", f"{namespace}:env:owner:{device}").strip() == b"0",
                    "Unexpected preexisting v11 owner")
        require(admin["PGDATABASE"] != db and admin["PGUSER"] != pg["PGUSER"] and
                sql("SELECT rolcreatedb OR rolsuper FROM pg_roles WHERE rolname=current_user;", admin) == "t",
                "Need a separate restore operator with database creation rights")
        require(sql("SELECT pg_get_userbyid(relowner)=current_user FROM pg_class WHERE oid='schema_version'::regclass;")
                == "t", "Migration must run as object owner")
        require(redis.scheme in ("redis", "rediss") and redis.hostname and prefix and terminal,
                "Invalid Redis scope")
        require(redis_cli("PING").strip() == b"PONG", "Missing Redis server")
        require(digest(Path(config["old_jar"])) == config["old_sha256"], "Old binary mismatch")
        require(config["dedicated_redis"] is True, "RDB requires a dedicated Redis instance")
        manifest(config["old_jar"], config["old_version"])
        manifest(os.environ["KODEX_MIGRATION_CLASSPATH"], config["target_version"])
        require(plistlib.loads(Path(config["backend_plist"]).read_bytes())["Label"] == os.environ["WRITER_LABEL"],
                "Unexpected backend launch unit")
        require(Path(config["launcher"]).is_absolute() and os.access(config["launcher"], os.X_OK),
                "Missing stable launcher")
        for key in ("app_role", "read_only_role", "zone"):
            require(isinstance(config[key], str), "Missing role or zone")
    elif phase == "verify-reconnected":
        verify_connections()
    elif phase == "drain":
        drain()
    elif phase == "verify-frozen":
        frozen()
    elif phase == "backup":
        backup()
    elif phase in ("verify-restore", "verify-10", "verify-11"):
        checkpoint(phase, {"verify-restore": 9, "verify-10": 10, "verify-11": 11}[phase])
    elif phase == "export":
        sys.exit(export())
    elif phase in ("migrate-10", "migrate-11"):
        exclusive()
        first = phase == "migrate-10"
        script = "v9-to-v10.sql" if first else "v10-to-v11.sql"
        args = ["-v", "manifest_sql=" + str(WINDOW / "staging.sql")] if first else []
        sp.run([*psql, "-v", "target_schema=" + schema, "-v", "app_role=" + config["app_role"],
                "-v", "read_only_role=" + config["read_only_role"], *args, "-f", HERE / script],
               env=pg, check=True)
    elif phase in ("activate", "recover"):
        activate(phase)
    else:
        raise ValueError("Unknown maintenance phase")


if __name__ == "__main__":
    try:
        main(sys.argv[1])
    except sp.CalledProcessError as error:
        sys.exit(error.returncode)
