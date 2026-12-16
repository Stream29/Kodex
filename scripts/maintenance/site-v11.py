"""Stopped-writer operations for watch-v11.py. All working files stay in its private window."""

import hashlib
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess as sp
import sys
import tempfile
import time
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
redis = urlsplit(config["redis_url"])
prefix = config["turn_prefix"]
terminal = config["terminal_prefix"]
redis_db = int(redis.path.lstrip("/") or "0")
scope = [db, schema, redis.hostname, redis.port or 6379, redis_db, prefix, terminal]
psql = ["psql", "-XwqAt", "-v", "ON_ERROR_STOP=1"]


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


def drain():
    # Keep the actual site ingress fence in place even on failure. No automatic reopen.
    sp.run(config["close_ingress"], check=True)
    sp.run(config["verify_closed"], check=True)
    with sp.Popen(psql, env=pg, text=True, stdin=sp.PIPE, stdout=sp.PIPE) as lock:
        try:
            lock.stdin.write(f"BEGIN; LOCK TABLE {ident}.schedules IN EXCLUSIVE MODE; SELECT 1;\n")
            lock.stdin.flush()
            require(lock.stdout.readline().strip() == "1", "Could not fence schedule claims")
            while True:
                result = export(check=True)
                if result == 0:
                    break
                if result != 2:
                    raise sp.CalledProcessError(result, "export")
                time.sleep(2)
            require(lock.poll() is None, "Lost schedule fence")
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


def frozen():
    sp.run(config["verify_closed"], check=True)
    require(version() == 9, "Unexpected source version")
    require(sql("""SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()
                   AND backend_type='client backend' AND pid<>pg_backend_pid();""") == "0",
            "Other clients still connected to the application database")
    require(export(check=True) == 0, "Undrained PG or Redis obligations")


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


def restore_check(pair):
    # A new database on the same PG17 cluster preserves exact role/ACL semantics.
    name = "kodex_restore_" + FREEZE
    env = dict(pg, PGDATABASE=name)
    sp.run(["createdb", "-w", "-T", "template0", name], env=pg, check=True)
    try:
        sp.run(["pg_restore", "-w", "-e", "-d", name, "pg.dump"], env=env, check=True)
        require(version(env) == 9 and catalog(env) == pair["catalog"], "Restored PostgreSQL mismatch")
    finally:
        sp.run(["dropdb", "-w", name], env=pg, check=True)
    with tempfile.TemporaryDirectory(prefix="restore-", dir="/tmp") as tmp:
        sock = Path(tmp) / "redis.sock"
        shutil.copyfile("redis.rdb", Path(tmp) / "restore.rdb")
        with sp.Popen(["redis-server", "--port", "0", "--unixsocket", str(sock),
                       "--dir", tmp, "--save", "", "--appendonly", "no",
                       "--dbfilename", "restore.rdb"]) as server:
            try:
                while not sock.exists():
                    require(server.poll() is None, "Redis restore failed")
                    time.sleep(.1)
                require(redis_cli("PING", sock=sock).strip() == b"PONG", "Redis unavailable")
                require(controls(sock) == pair["controls"], "Redis FIFO mismatch")
            finally:
                server.terminate()


def checkpoint(phase, expected):
    pair = read("pair.json")
    require(pair["scope"] == scope and pair["freeze"] == FREEZE, "Wrong backup pair")
    if expected == 9:
        restore_check(pair)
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


def main(phase):
    if phase == "preflight":
        for name in ("psql", "pg_dump", "pg_restore", "createdb", "dropdb", "redis-cli", "redis-server"):
            require(shutil.which(name), "Missing " + name)
        for name in ("close_ingress", "verify_closed"):
            cmd = config[name]
            require(isinstance(cmd, list) and cmd and Path(cmd[0]).is_absolute()
                    and os.access(cmd[0], os.X_OK), "Missing ingress operation")
        require(sql("SHOW server_version_num;").startswith("17") and version() == 9, "Need PG17 v9")
        require(sql("SELECT current_schema();") == schema, "Unexpected schema")
        require(redis.scheme in ("redis", "rediss") and redis.hostname and prefix and terminal,
                "Invalid Redis scope")
        require(redis_cli("PING").strip() == b"PONG", "Missing Redis server")
        require(digest(Path(config["old_jar"])) == config["old_sha256"], "Old binary mismatch")
        require(config["dedicated_redis"] is True, "RDB requires a dedicated Redis instance")
        for key in ("app_role", "read_only_role", "zone"):
            require(isinstance(config[key], str), "Missing role or zone")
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
        first = phase == "migrate-10"
        script = "v9-to-v10.sql" if first else "v10-to-v11.sql"
        args = ["-v", "manifest_sql=" + str(WINDOW / "staging.sql")] if first else []
        sp.run([*psql, "-v", "target_schema=" + schema, "-v", "app_role=" + config["app_role"],
                "-v", "read_only_role=" + config["read_only_role"], *args, "-f", HERE / script],
               env=pg, check=True)
    else:
        raise ValueError("Unknown maintenance phase")


if __name__ == "__main__":
    try:
        main(sys.argv[1])
    except sp.CalledProcessError as error:
        sys.exit(error.returncode)
