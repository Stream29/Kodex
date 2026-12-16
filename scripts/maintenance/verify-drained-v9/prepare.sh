#!/bin/bash
# Compile only the v9 changed files, as friends of the unmodified release.
set -euo pipefail
umask 077
here=$(cd "$(dirname "$0")" && pwd)
jar=${1:?absolute release JAR}
classes=${2:?new absolute classes directory}
[[ $jar = /* && $classes = /* && ! -e $classes ]]
[[ $(shasum -a 256 "$jar" | cut -d ' ' -f 1) = 8e0ca341d3443284c103ad816b566aa7622c52ee8a8b352a3f4a75d4f5f69f5e ]]
src=$(mktemp -d)
trap 'rm -rf "$src"' EXIT
base=app/cloud-backend/src/main/kotlin/io/github/stream29/kodex/app/cloudbackend
for name in CloudBackendMain CloudBackendServerImpl EnvironmentCallDispatcher FileTransferHub EnvironmentAcpBridge EnvironmentConnectionHubImpl CloudNotificationHookDispatcher; do
    git show "2ad3af4218afc8c9359ee755bfb304e615bb45ae:$base/$name.kt" > "$src/$name.kt"
done
git -C "$src" apply --unidiff-zero --whitespace=error "$here/v9.patch"
cache=${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1
compiler=("$cache"/org.jetbrains.kotlin/kotlin-compiler-embeddable/2.4.20/*/*.jar)
annotations=("$cache"/org.jetbrains/annotations/23.0.0/*/annotations-23.0.0.jar)
"${JAVA_HOME:?Java 25}/bin/java" -cp "${compiler[0]}:${annotations[0]}:$jar" \
    org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 25 \
    -classpath "$jar" -Xfriend-paths="$jar" -module-name io.github.stream29_app-cloud-backend \
    -d "$src/classes" "$src"/*.kt "$here/DrainV9.kt"
mv "$src/classes" "$classes"
