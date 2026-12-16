#!/bin/bash
# Build a single v9-only overlay; never replace the release archive.
set -euo pipefail
umask 077
jar=${1:?absolute v9 release JAR}
out=${2:?new absolute classes directory}
[[ $jar = /* && $out = /* && ! -e $out ]]
[[ $(shasum -a 256 "$jar" | cut -d ' ' -f 1) = 8e0ca341d3443284c103ad816b566aa7622c52ee8a8b352a3f4a75d4f5f69f5e ]]
src=$(mktemp -d)
trap 'rm -rf "$src"' EXIT
base=app/cloud-backend/src/main/kotlin/io/github/stream29/kodex/app/cloudbackend
git show "2ad3af4218afc8c9359ee755bfb304e615bb45ae:$base/CloudBusinessJetty.kt" > "$src/CloudBusinessJetty.kt"
git -C "$src" apply --whitespace=error - <<'PATCH'
--- a/CloudBusinessJetty.kt
+++ b/CloudBusinessJetty.kt
@@ -75,6 +75,24 @@
                 }
             }
         }
+        // Maintenance upstream: exactly one TLS connector, pinned to the front door.
+        val connector = connectors.single() as ServerConnector
+        require(connector.host == "127.0.0.1")
+        val tls = connector.connectionFactories.filterIsInstance<SslConnectionFactory>().single()
+        require(connector.defaultConnectionFactory === tls)
+        val file = java.nio.file.Path.of(requireNotNull(System.getenv("KODEX_INGRESS_CERT")))
+        val peer = java.nio.file.Files.newInputStream(file).use { input ->
+            java.security.cert.CertificateFactory.getInstance("X.509")
+                .generateCertificates(input).single() as java.security.cert.X509Certificate
+        }
+        peer.checkValidity()
+        require(peer.basicConstraints < 0 && peer.extendedKeyUsage?.contains("1.3.6.1.5.5.7.3.2") == true)
+        val pins = java.security.KeyStore.getInstance("PKCS12").apply {
+            load(null, null)
+            setCertificateEntry("ingress", peer)
+        }
+        tls.sslContextFactory.trustStore = pins
+        tls.sslContextFactory.needClientAuth = true
         onServerConfigured(this)
     }
 }
PATCH
cache=${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1
compiler=("$cache"/org.jetbrains.kotlin/kotlin-compiler-embeddable/2.4.20/*/*.jar)
annotations=("$cache"/org.jetbrains/annotations/23.0.0/*/annotations-23.0.0.jar)
"${JAVA_HOME:?Java 25}/bin/java" -cp "${compiler[0]}:${annotations[0]}:$jar" \
    org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 25 \
    -classpath "$jar" -Xfriend-paths="$jar" -module-name io.github.stream29_app-cloud-backend \
    -d "$src/classes" "$src/CloudBusinessJetty.kt"
mv "$src/classes" "$out"
