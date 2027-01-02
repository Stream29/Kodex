#!/usr/bin/env sh
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
REPO_ROOT=$(CDPATH= cd -- "$SCRIPT_DIR/../.." && pwd)
SMOKE_SRC="$SCRIPT_DIR/ResponsesWireSmoke.kt"

if [ ! -f "$SMOKE_SRC" ]; then
    printf 'ERROR: missing smoke source: %s\n' "$SMOKE_SRC" >&2
    exit 1
fi

TIMEOUT_SEC="${KODEX_SMOKE_TIMEOUT_SEC:-60}"
case "$TIMEOUT_SEC" in
    ''|*[!0-9]*|0)
        printf 'ERROR: KODEX_SMOKE_TIMEOUT_SEC must be a positive integer, got: %s\n' "$TIMEOUT_SEC" >&2
        exit 1
        ;;
esac

java_major_version() {
    "$1" -version 2>&1 | sed -n 's/.*version "\([0-9][0-9]*\).*/\1/p' | head -n 1
}

is_jdk25_or_newer() {
    candidate="$1"
    [ -x "$candidate" ] || return 1
    major=$(java_major_version "$candidate")
    case "$major" in
        ''|*[!0-9]*) return 1 ;;
    esac
    [ "$major" -ge 25 ]
}

resolve_java_bin() {
    if [ -n "${KODEX_SMOKE_JAVA_HOME:-}" ]; then
        if is_jdk25_or_newer "$KODEX_SMOKE_JAVA_HOME/bin/java"; then
            printf '%s\n' "$KODEX_SMOKE_JAVA_HOME/bin/java"
            return 0
        fi
        printf 'ERROR: KODEX_SMOKE_JAVA_HOME does not point to JDK 25+: %s\n' "$KODEX_SMOKE_JAVA_HOME" >&2
        return 1
    fi

    if [ -n "${JAVA_HOME:-}" ] && is_jdk25_or_newer "$JAVA_HOME/bin/java"; then
        printf '%s\n' "$JAVA_HOME/bin/java"
        return 0
    fi

    if [ -x /usr/libexec/java_home ]; then
        for mac_spec in 25 25+; do
            mac_home=$(/usr/libexec/java_home -v "$mac_spec" 2>/dev/null || true)
            if [ -n "$mac_home" ] && is_jdk25_or_newer "$mac_home/bin/java"; then
                printf '%s\n' "$mac_home/bin/java"
                return 0
            fi
        done
    fi

    path_java=$(command -v java 2>/dev/null || true)
    if [ -n "$path_java" ] && is_jdk25_or_newer "$path_java"; then
        printf '%s\n' "$path_java"
        return 0
    fi

    for candidate in \
        "$HOME/Library/Java/JavaVirtualMachines"/*/Contents/Home/bin/java \
        /Library/Java/JavaVirtualMachines/*/Contents/Home/bin/java \
        "$HOME/.gradle/jdks"/*/bin/java \
        "$HOME/.gradle/jdks"/*/Contents/Home/bin/java; do
        if is_jdk25_or_newer "$candidate"; then
            printf '%s\n' "$candidate"
            return 0
        fi
    done

    printf 'ERROR: JDK 25+ is required to compile and run ResponsesWireSmoke. Set JAVA_HOME or KODEX_SMOKE_JAVA_HOME.\n' >&2
    return 1
}

JAVA_BIN=$(resolve_java_bin)
RESOLVED_JAVA_HOME=$(CDPATH= cd -- "$(dirname -- "$JAVA_BIN")/.." && pwd)

TMP_DIR=$(mktemp -d "${TMPDIR:-/tmp}/kodex-responses-wire-smoke.XXXXXX")
SMOKE_PID=""
WATCHDOG_PID=""

cleanup() {
    if [ -n "$SMOKE_PID" ]; then
        if kill -0 "$SMOKE_PID" 2>/dev/null; then
            kill -TERM "$SMOKE_PID" 2>/dev/null || true
            wait_tries=0
            while [ "$wait_tries" -lt 3 ] && kill -0 "$SMOKE_PID" 2>/dev/null; do
                sleep 1
                wait_tries=$((wait_tries + 1))
            done
            if kill -0 "$SMOKE_PID" 2>/dev/null; then
                kill -KILL "$SMOKE_PID" 2>/dev/null || true
            fi
        fi
        wait "$SMOKE_PID" 2>/dev/null || true
        SMOKE_PID=""
    fi
    if [ -n "$WATCHDOG_PID" ]; then
        kill "$WATCHDOG_PID" 2>/dev/null || true
        wait "$WATCHDOG_PID" 2>/dev/null || true
        WATCHDOG_PID=""
    fi
    rm -rf "$TMP_DIR"
}

on_int() {
    trap - EXIT INT TERM
    cleanup
    exit 130
}

on_term() {
    trap - EXIT INT TERM
    cleanup
    exit 143
}

trap cleanup EXIT
trap on_int INT
trap on_term TERM

resolve_cached_gradle_bin() {
    wrapper_props="$REPO_ROOT/gradle/wrapper/gradle-wrapper.properties"
    if [ ! -f "$wrapper_props" ]; then
        printf 'ERROR: missing %s; set KODEX_SMOKE_RUNTIME_CP and KODEX_SMOKE_COMPILER_CP for direct offline run.\n' "$wrapper_props" >&2
        return 1
    fi
    dist_url=$(sed -n 's/^distributionUrl=//p' "$wrapper_props" | head -n 1 | tr -d '\r')
    dist_zip=${dist_url##*/}
    dist_stem=${dist_zip%.zip}
    if [ -z "$dist_stem" ]; then
        printf 'ERROR: could not parse distributionUrl in %s.\n' "$wrapper_props" >&2
        return 1
    fi
    gradle_user_home="${GRADLE_USER_HOME:-$HOME/.gradle}"
    for candidate in "$gradle_user_home/wrapper/dists/$dist_stem"/*/gradle-*/bin/gradle; do
        if [ -x "$candidate" ]; then
            printf '%s\n' "$candidate"
            return 0
        fi
    done
    printf 'ERROR: offline smoke requires cached Gradle distribution %s under %s/wrapper/dists (will not download over network).\n' "$dist_stem" "$gradle_user_home" >&2
    return 1
}

if [ -n "${KODEX_SMOKE_RUNTIME_CP:-}" ] && [ -n "${KODEX_SMOKE_COMPILER_CP:-}" ]; then
    RUNTIME_CP="$KODEX_SMOKE_RUNTIME_CP"
    COMPILER_CP="$KODEX_SMOKE_COMPILER_CP"
else
    INIT_SCRIPT="$TMP_DIR/resolve-classpaths.init.gradle"
    RUNTIME_CP_FILE="$TMP_DIR/runtime.cp"
    COMPILER_CP_FILE="$TMP_DIR/compiler.cp"

    cat > "$INIT_SCRIPT" <<'EOF'
gradle.afterProject { proj ->
    if (proj.path == ":provider-llm") {
        proj.tasks.register("exportResponsesWireSmokeClasspaths") {
            def jvmJarTask = proj.tasks.named("jvmJar")
            def runtimeConf = proj.configurations.getByName("jvmRuntimeClasspath")
            dependsOn(jvmJarTask)
            dependsOn(runtimeConf)
            doLast {
                def runtimeOutPath = proj.providers.gradleProperty("kodex.smoke.runtimeCpOut").orNull
                def compilerOutPath = proj.providers.gradleProperty("kodex.smoke.compilerCpOut").orNull
                if (runtimeOutPath == null || runtimeOutPath.trim().isEmpty()) {
                    throw new IllegalStateException("Missing -Pkodex.smoke.runtimeCpOut")
                }
                if (compilerOutPath == null || compilerOutPath.trim().isEmpty()) {
                    throw new IllegalStateException("Missing -Pkodex.smoke.compilerCpOut")
                }

                def runtimeFiles = []
                runtimeFiles.addAll(jvmJarTask.get().outputs.files.files)
                runtimeFiles.addAll(runtimeConf.resolve())
                def runtimeCp = runtimeFiles
                    .findAll { it.exists() }
                    .collect { it.absolutePath }
                    .unique()
                    .join(File.pathSeparator)

                def compilerFiles = []
                def compilerConf = proj.configurations.findByName("kotlinCompilerClasspath")
                if (compilerConf == null || !compilerConf.isCanBeResolved()) {
                    compilerConf = proj.configurations.findByName("kotlinBuildToolsApiClasspath")
                }
                if (compilerConf != null && compilerConf.isCanBeResolved()) {
                    compilerFiles.addAll(compilerConf.resolve())
                }
                if (!compilerFiles.any { it.name.startsWith("kotlin-compiler-embeddable") }) {
                    def kotlinVersion = proj.extensions
                        .getByType(org.gradle.api.artifacts.VersionCatalogsExtension)
                        .named("libs")
                        .findVersion("kotlin")
                        .get()
                        .requiredVersion
                    def detached = proj.configurations.detachedConfiguration(
                        proj.dependencies.create("org.jetbrains.kotlin:kotlin-compiler-embeddable:${kotlinVersion}")
                    )
                    detached.transitive = true
                    compilerFiles.addAll(detached.resolve())
                }
                def compilerCp = compilerFiles
                    .findAll { it.exists() }
                    .collect { it.absolutePath }
                    .unique()
                    .join(File.pathSeparator)

                new File(runtimeOutPath).setText(runtimeCp, "UTF-8")
                new File(compilerOutPath).setText(compilerCp, "UTF-8")
            }
        }
    }
}
EOF

    (
        cd "$REPO_ROOT"
        CACHED_GRADLE_BIN=$(resolve_cached_gradle_bin)
        env -u HTTP_PROXY -u HTTPS_PROXY -u http_proxy -u https_proxy \
            -u GITHUB_TOKEN -u GH_TOKEN -u GPR_USER -u GPR_KEY \
            JAVA_HOME="$RESOLVED_JAVA_HOME" \
            "$CACHED_GRADLE_BIN" -q \
            --offline \
            "-Dorg.gradle.java.home=$RESOLVED_JAVA_HOME" \
            --no-configuration-cache \
            --init-script "$INIT_SCRIPT" \
            "-Pkodex.smoke.runtimeCpOut=$RUNTIME_CP_FILE" \
            "-Pkodex.smoke.compilerCpOut=$COMPILER_CP_FILE" \
            :provider-llm:exportResponsesWireSmokeClasspaths
    )

    if [ ! -s "$RUNTIME_CP_FILE" ] || [ ! -s "$COMPILER_CP_FILE" ]; then
        printf 'ERROR: failed to resolve :provider-llm runtime/compiler classpaths.\n' >&2
        exit 1
    fi

    RUNTIME_CP=$(cat "$RUNTIME_CP_FILE")
    COMPILER_CP=$(cat "$COMPILER_CP_FILE")
fi

SMOKE_JAR="$TMP_DIR/responses-wire-smoke.jar"
"$JAVA_BIN" \
    --enable-native-access=ALL-UNNAMED \
    -cp "$COMPILER_CP" \
    org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib \
    -no-reflect \
    -jvm-target 25 \
    -classpath "$RUNTIME_CP" \
    -d "$SMOKE_JAR" \
    "$SMOKE_SRC"

"$JAVA_BIN" \
    --enable-native-access=ALL-UNNAMED \
    "-Dkodex.smoke.timeoutSeconds=$TIMEOUT_SEC" \
    -cp "$SMOKE_JAR:$RUNTIME_CP" \
    ResponsesWireSmoke &
SMOKE_PID=$!

(
    SLEEP_PID=""
    on_watchdog_stop() {
        if [ -n "$SLEEP_PID" ]; then
            kill "$SLEEP_PID" 2>/dev/null || true
        fi
        exit 0
    }
    trap on_watchdog_stop TERM INT
    sleep "$TIMEOUT_SEC" &
    SLEEP_PID=$!
    wait "$SLEEP_PID" || exit 0
    if kill -0 "$SMOKE_PID" 2>/dev/null; then
        printf 'ERROR: responses-wire-smoke exceeded %ss hard timeout; terminating PID %s.\n' "$TIMEOUT_SEC" "$SMOKE_PID" >&2
        kill -TERM "$SMOKE_PID" 2>/dev/null || true
        sleep 2
        kill -KILL "$SMOKE_PID" 2>/dev/null || true
    fi
) </dev/null &
WATCHDOG_PID=$!

set +e
wait "$SMOKE_PID"
SMOKE_STATUS=$?
set -e
SMOKE_PID=""

kill "$WATCHDOG_PID" 2>/dev/null || true
wait "$WATCHDOG_PID" 2>/dev/null || true
WATCHDOG_PID=""

exit "$SMOKE_STATUS"
