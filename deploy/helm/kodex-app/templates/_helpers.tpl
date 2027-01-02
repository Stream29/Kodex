{{- /*
  Single-table HU39 R3 phase derivation helpers and strict fail-fast contract validators for kodex-app.
  - Abolishes global legacy layout flags and mixed-version special-casing.
  - Derives every role's release slot (source vs target), replicas, strategy, L7 stage, Service selector,
    and Bridge lifecycle strictly from operation.phase.
  - Never uses lookup or tpl, and never injects operation.phase into unrelated PodTemplates.
*/ -}}

{{- define "kodex-app.allPhases" -}}
adopt prepare-l7 arm worker reset guard bridge b-only shrink api grow dual-route a-only retire serving admin stop-worker maintenance stopped start-worker start-app
{{- end -}}

{{- define "kodex-app.rollingPhases" -}}
arm worker reset guard bridge b-only shrink api grow dual-route a-only retire
{{- end -}}

{{- define "kodex-app.bClassPhases" -}}
stop-worker maintenance stopped start-worker start-app
{{- end -}}

{{- define "kodex-app.l7Enabled" -}}
{{- if or (eq .Values.ingress.mode "l7") (eq .Values.operation.phase "prepare-l7") -}}
true
{{- end -}}
{{- end -}}

{{- define "kodex-app.bridgeGuardEnabled" -}}
{{- if has .Values.operation.phase (list "guard" "bridge" "b-only" "shrink" "api" "grow" "dual-route" "a-only" "retire") -}}
true
{{- end -}}
{{- end -}}

{{- define "kodex-app.bridgeDeploymentEnabled" -}}
{{- if has .Values.operation.phase (list "bridge" "b-only" "shrink" "api" "grow" "dual-route" "a-only") -}}
true
{{- end -}}
{{- end -}}

{{- define "kodex-app.apiFromL7PolicyEnabled" -}}
{{- if not (include "kodex-app.l7Enabled" .) -}}
{{- else if eq .Values.operation.phase "prepare-l7" -}}
  {{- if has .Values.prepareL7.stage (list "install-policies" "restore-api-1" "restore-api-2" "start-l7" "cutover-l7") -}}
true
  {{- end -}}
{{- else -}}
true
{{- end -}}
{{- end -}}

{{- /* Release slot per role: "source" or "target". */ -}}
{{- define "kodex-app.apiReleaseSlot" -}}
{{- if has .Values.operation.phase (list "adopt" "prepare-l7" "arm" "worker" "reset" "guard" "bridge" "b-only" "shrink" "stop-worker" "maintenance" "stopped" "start-worker") -}}
source
{{- else if has .Values.operation.phase (list "api" "grow" "dual-route" "a-only" "retire" "serving" "admin" "start-app") -}}
target
{{- else -}}
{{- fail (printf "kodex-app: unsupported operation.phase %q" .Values.operation.phase) -}}
{{- end -}}
{{- end -}}

{{- define "kodex-app.workerReleaseSlot" -}}
{{- if has .Values.operation.phase (list "adopt" "prepare-l7" "arm" "stop-worker" "maintenance" "stopped") -}}
source
{{- else if has .Values.operation.phase (list "worker" "reset" "guard" "bridge" "b-only" "shrink" "api" "grow" "dual-route" "a-only" "retire" "serving" "admin" "start-worker" "start-app") -}}
target
{{- else -}}
{{- fail (printf "kodex-app: unsupported operation.phase %q" .Values.operation.phase) -}}
{{- end -}}
{{- end -}}

{{- define "kodex-app.adminReleaseSlot" -}}
{{- if has .Values.operation.phase (list "adopt" "prepare-l7" "arm" "worker" "reset" "guard" "bridge" "b-only" "shrink" "api" "grow" "dual-route" "a-only" "retire" "stop-worker" "maintenance" "stopped" "start-worker") -}}
source
{{- else if eq .Values.operation.phase "serving" -}}
  {{- if .Values.operation.adminTailPending -}}
source
  {{- else -}}
target
  {{- end -}}
{{- else if has .Values.operation.phase (list "admin" "start-app") -}}
target
{{- else -}}
{{- fail (printf "kodex-app: unsupported operation.phase %q" .Values.operation.phase) -}}
{{- end -}}
{{- end -}}

{{- define "kodex-app.apiReplicas" -}}
{{- if eq .Values.operation.phase "prepare-l7" -}}
  {{- $st := .Values.prepareL7.stage -}}
  {{- if has $st (list "drain-api" "install-policies") -}}
0
  {{- else if eq $st "restore-api-1" -}}
1
  {{- else -}}
{{- int .Values.api.replicas -}}
  {{- end -}}
{{- else if has .Values.operation.phase (list "shrink" "api") -}}
1
{{- else if has .Values.operation.phase (list "stopped" "start-worker") -}}
0
{{- else -}}
{{- int .Values.api.replicas -}}
{{- end -}}
{{- end -}}

{{- define "kodex-app.workerReplicas" -}}
{{- if has .Values.operation.phase (list "stop-worker" "maintenance" "stopped") -}}
0
{{- else -}}
1
{{- end -}}
{{- end -}}

{{- define "kodex-app.workerAllowsRollingUpdate" -}}
{{- if has .Values.operation.phase (list "arm" "worker") -}}
true
{{- end -}}
{{- end -}}

{{- define "kodex-app.adminReplicas" -}}
{{- if has .Values.operation.phase (list "stopped" "start-worker") -}}
0
{{- else -}}
1
{{- end -}}
{{- end -}}

{{- define "kodex-app.l7Replicas" -}}
{{- if not (include "kodex-app.l7Enabled" .) -}}
0
{{- else if eq .Values.operation.phase "prepare-l7" -}}
  {{- if has .Values.prepareL7.stage (list "start-l7" "cutover-l7") -}}
{{- int .Values.l7.replicas -}}
  {{- else -}}
0
  {{- end -}}
{{- else -}}
{{- int .Values.l7.replicas -}}
{{- end -}}
{{- end -}}

{{- /* Service/kodex-api selector mode: "api" | "isolated" | "l7". */ -}}
{{- define "kodex-app.apiServiceSelectorMode" -}}
{{- if eq .Values.operation.phase "prepare-l7" -}}
  {{- $st := .Values.prepareL7.stage -}}
  {{- if eq $st "stage-proxy" -}}
api
  {{- else if eq $st "cutover-l7" -}}
l7
  {{- else -}}
isolated
  {{- end -}}
{{- else if eq .Values.ingress.mode "l7" -}}
l7
{{- else -}}
api
{{- end -}}
{{- end -}}

{{- /* L7 Caddyfile stage: "a-only" | "b-only" | "dual-route" | "maintenance". */ -}}
{{- define "kodex-app.l7Stage" -}}
{{- if has .Values.operation.phase (list "b-only" "shrink" "api" "grow") -}}
b-only
{{- else if eq .Values.operation.phase "dual-route" -}}
dual-route
{{- else if has .Values.operation.phase (list "maintenance" "stopped" "start-worker" "start-app") -}}
maintenance
{{- else -}}
a-only
{{- end -}}
{{- end -}}

{{- define "kodex-app.l7SourceVersionHeader" -}}
{{- if or (has .Values.operation.phase (list "adopt" "prepare-l7")) (kindIs "invalid" .Values.releases.source) -}}
none
{{- else -}}
{{- .Values.releases.source.version -}}
{{- end -}}
{{- end -}}

{{- define "kodex-app.l7TargetVersionHeader" -}}
{{- if has .Values.operation.phase (list "adopt" "prepare-l7") -}}
{{- .Values.releases.source.version -}}
{{- else -}}
{{- .Values.releases.target.version -}}
{{- end -}}
{{- end -}}

{{- define "kodex-app.l7BridgeDeadlineHeader" -}}
{{- if eq .Values.operation.phase "dual-route" -}}
{{- printf "%d" (int64 .Values.l7.bridgeDeadlineEpoch) -}}
{{- else -}}
0
{{- end -}}
{{- end -}}

{{- define "kodex-app.imageRef" -}}
{{- $runtime := .runtime -}}
{{- $img := .image -}}
{{- if eq $runtime "jvm" -}}
  {{- if not (contains "/" $img.repository) -}}
    {{- fail (printf "kodex-app: jvm image repository %q must include a registry prefix" $img.repository) -}}
  {{- end -}}
  {{- if not (kindIs "invalid" $img.tag) -}}
    {{- fail "kodex-app: jvm image must pin by digest with tag=null" -}}
  {{- end -}}
  {{- if or (kindIs "invalid" $img.digest) (not (regexMatch "^sha256:[0-9a-f]{64}$" (toString $img.digest))) -}}
    {{- fail "kodex-app: jvm image requires sha256 digest" -}}
  {{- end -}}
  {{- printf "%s@%s" $img.repository $img.digest -}}
{{- else if eq $runtime "frozen-aot" -}}
  {{- $hasTag := not (kindIs "invalid" $img.tag) -}}
  {{- $hasDigest := not (kindIs "invalid" $img.digest) -}}
  {{- if and (not $hasTag) (not $hasDigest) -}}
    {{- fail "kodex-app: frozen-aot image requires non-floating tag or sha256 digest" -}}
  {{- end -}}
  {{- if and $hasTag (eq (lower (toString $img.tag)) "latest") -}}
    {{- fail "kodex-app: floating :latest tag is forbidden" -}}
  {{- end -}}
  {{- if and $hasTag $hasDigest -}}
    {{- printf "%s:%s@%s" $img.repository $img.tag $img.digest -}}
  {{- else if $hasDigest -}}
    {{- printf "%s@%s" $img.repository $img.digest -}}
  {{- else -}}
    {{- printf "%s:%s" $img.repository $img.tag -}}
  {{- end -}}
{{- else -}}
  {{- fail (printf "kodex-app: unsupported release runtime %q" $runtime) -}}
{{- end -}}
{{- end -}}

{{- define "kodex-app.l7ImageRef" -}}
{{- $img := .Values.l7.image -}}
{{- if or (kindIs "invalid" $img.digest) (not (regexMatch "^sha256:[0-9a-f]{64}$" (toString $img.digest))) -}}
  {{- fail "kodex-app: l7 image requires sha256 digest" -}}
{{- end -}}
{{- if not (kindIs "invalid" $img.tag) -}}
  {{- if eq (lower (toString $img.tag)) "latest" -}}
    {{- fail "kodex-app: l7 floating :latest tag is forbidden" -}}
  {{- end -}}
  {{- printf "%s:%s@%s" $img.repository $img.tag $img.digest -}}
{{- else -}}
  {{- printf "%s@%s" $img.repository $img.digest -}}
{{- end -}}
{{- end -}}

{{- define "kodex-app.validateJvmFlags" -}}
{{- $label := .label -}}
{{- $flags := .flags -}}
{{- $forbidden := list "-jar" "-cp" "-classpath" "--class-path" "-m" "--module" "-javaagent" "-agentlib" "-agentpath" "-XX:OnError" "-XX:OnOutOfMemoryError" "-XX:AOTCache" "-XX:AOTMode" "-XX:AOTConfiguration" -}}
{{- range $flag := $flags -}}
  {{- if not (hasPrefix "-" $flag) -}}
    {{- fail (printf "kodex-app: %s JVM flag %q must start with '-'" $label $flag) -}}
  {{- end -}}
  {{- range $bad := $forbidden -}}
    {{- if or (eq $flag $bad) (hasPrefix (printf "%s=" $bad) $flag) (hasPrefix (printf "%s:" $bad) $flag) -}}
      {{- fail (printf "kodex-app: %s forbids JVM flag %q" $label $flag) -}}
    {{- end -}}
  {{- end -}}
{{- end -}}
{{- end -}}

{{- define "kodex-app.jvmCloudArgs" -}}
{{- $cfg := . -}}
- {{ printf "-Xms%s" $cfg.xms | quote }}
- {{ printf "-Xmx%s" $cfg.xmx | quote }}
{{- range $flag := $cfg.gcFlags }}
- {{ $flag | quote }}
{{- end }}
- {{ printf "-Djavax.net.ssl.trustStore=%s" $cfg.trustStore.path | quote }}
- {{ printf "-Djavax.net.ssl.trustStorePassword=%s" $cfg.trustStore.password | quote }}
{{- if $cfg.proxy.enabled }}
- {{ printf "-Dhttp.proxyHost=%s" $cfg.proxy.host | quote }}
- {{ printf "-Dhttp.proxyPort=%d" (int $cfg.proxy.port) | quote }}
- {{ printf "-Dhttps.proxyHost=%s" $cfg.proxy.host | quote }}
- {{ printf "-Dhttps.proxyPort=%d" (int $cfg.proxy.port) | quote }}
- {{ printf "-Dhttp.nonProxyHosts=%s" $cfg.proxy.nonProxyHosts | quote }}
{{- end }}
{{- range $flag := $cfg.extraJvmArgs }}
- {{ $flag | quote }}
{{- end }}
- "-jar"
- "/opt/kodex/app.jar"
{{- end -}}

{{- define "kodex-app.jvmAdminArgs" -}}
{{- $cfg := . -}}
- {{ printf "-Xms%s" $cfg.xms | quote }}
- {{ printf "-Xmx%s" $cfg.xmx | quote }}
{{- range $flag := $cfg.extraJvmArgs }}
- {{ $flag | quote }}
{{- end }}
- "-jar"
- "/opt/kodex/app.jar"
{{- end -}}

{{- define "kodex-app.bridgePort" -}}
{{- if not (kindIs "invalid" .Values.bridge.frozenSourceApi) -}}
{{- int .Values.bridge.frozenSourceApi.port -}}
{{- else -}}
{{- int .Values.api.port -}}
{{- end -}}
{{- end -}}

{{- /* Shared API / Bridge PodSpec renderer; Bridge passes its independent frozenSourceApi snapshot and forbids jvmDefaults fallback (P1-6). */ -}}
{{- define "kodex-app.apiLikePodSpec" -}}
{{- $root := .root -}}
{{- $rel := .release -}}
{{- $apiSpec := default $root.Values.api .apiSpec -}}
{{- $webPushEnabled := $root.Values.webPush.enabled -}}
{{- if hasKey . "webPushEnabled" -}}
{{- $webPushEnabled = .webPushEnabled -}}
{{- end -}}
{{- $forbidJvmDefaultsFallback := false -}}
{{- if hasKey . "forbidJvmDefaultsFallback" -}}
{{- $forbidJvmDefaultsFallback = .forbidJvmDefaultsFallback -}}
{{- end -}}
{{- $jvm := $rel.jvm -}}
{{- if eq $rel.runtime "jvm" -}}
  {{- if kindIs "invalid" $jvm -}}
    {{- if $forbidJvmDefaultsFallback -}}
      {{- fail "kodex-app: Bridge B with runtime=jvm requires explicit frozen releases.source.jvm (fallback to mutable jvmDefaults is forbidden)" -}}
    {{- end -}}
    {{- $jvm = $root.Values.jvmDefaults -}}
  {{- end -}}
{{- end -}}
{{- $presealEnabled := and (eq $rel.runtime "jvm") (not (kindIs "invalid" $rel.presealMount)) $rel.presealMount.api -}}
{{- $presealCli := and $presealEnabled $rel.presealMount.passCliFlags -}}
{{- $presealStateSizeLimit := $root.Values.preseal.stateVolumeSizeLimit -}}
{{- if and (hasKey $apiSpec "presealStateVolumeSizeLimit") (not (kindIs "invalid" $apiSpec.presealStateVolumeSizeLimit)) -}}
{{- $presealStateSizeLimit = $apiSpec.presealStateVolumeSizeLimit -}}
{{- end -}}
{{- if eq $rel.runtime "jvm" }}
serviceAccountName: default
automountServiceAccountToken: false
{{- else if eq $rel.runtime "frozen-aot" }}
{{- if not $rel.frozenAot.api.omitServiceAccount }}
serviceAccountName: default
{{- end }}
{{- else }}
{{- fail (printf "kodex-app: unsupported release runtime %q" $rel.runtime) }}
{{- end }}
terminationGracePeriodSeconds: {{ int $apiSpec.terminationGracePeriodSeconds }}
securityContext:
  runAsNonRoot: true
  runAsUser: 10001
  runAsGroup: 10001
  fsGroup: 10001
containers:
  - name: kodex-api
    image: {{ include "kodex-app.imageRef" (dict "runtime" $rel.runtime "image" $rel.images.cloud) | quote }}
    imagePullPolicy: {{ $rel.images.cloud.pullPolicy }}
    args:
{{- if eq $rel.runtime "jvm" }}
{{- include "kodex-app.jvmCloudArgs" $jvm.api | nindent 6 }}
{{- end }}
      - serve
      - --role
      - api
      - --host
      - 0.0.0.0
      - --port
      - {{ $apiSpec.port | toString | quote }}
      - --tls-cert
      - /run/secrets/tls/tls.crt
      - --tls-key
      - /run/secrets/tls/tls.key
      - --pg-host
      - {{ $root.Values.postgres.host }}
      - --pg-port
      - {{ $root.Values.postgres.port | toString | quote }}
      - --pg-database
      - {{ $root.Values.postgres.database }}
      - --pg-user
      - {{ $root.Values.postgres.appUser }}
      - --pg-ro-user
      - {{ $root.Values.postgres.roUser }}
      - --pg-pool-max-size
      - {{ $apiSpec.pgPoolMaxSize | toString | quote }}
      - --pg-ro-pool-max-size
      - {{ $apiSpec.pgRoPoolMaxSize | toString | quote }}
      - --redis-uri
      - {{ $root.Values.redis.uri }}
{{- if $presealCli }}
      - --preseal-file
      - /run/kodex/migration-directive/directive.json
      - --preseal-status-file
      - /var/lib/kodex-migration/status.json
{{- end }}
    ports:
      - name: https
        containerPort: {{ int $apiSpec.port }}
    env:
{{- if eq $rel.runtime "frozen-aot" }}
      - name: KODEX_AOT_MODE
        value: {{ $rel.frozenAot.api.aotMode | quote }}
      - name: KODEX_AOT_LOG
        value: {{ $rel.frozenAot.api.aotLog | quote }}
      - name: KODEX_EXTRA_JAVA_OPTS
        value: {{ $rel.frozenAot.api.extraJavaOpts | quote }}
      - name: KODEX_TURN_KEY_PREFIX
        valueFrom:
          configMapKeyRef:
            name: {{ $root.Values.runtimeConfigMap }}
            key: KODEX_TURN_KEY_PREFIX
{{- else }}
      - name: KODEX_TURN_KEY_PREFIX
        value: {{ $rel.turnKeys.turnKeyPrefix | quote }}
{{- if not (kindIs "invalid" $rel.turnKeys.admissionKeyPrefix) }}
      - name: KODEX_TURN_ADMISSION_KEY_PREFIX
        value: {{ $rel.turnKeys.admissionKeyPrefix | quote }}
{{- end }}
{{- if not (kindIs "invalid" $rel.turnKeys.envTerminalKeyPrefix) }}
      - name: KODEX_ENV_TERMINAL_KEY_PREFIX
        value: {{ $rel.turnKeys.envTerminalKeyPrefix | quote }}
{{- end }}
{{- end }}
{{- if $presealEnabled }}
      - name: KODEX_PRESEAL_FILE
        value: /run/kodex/migration-directive/directive.json
      - name: KODEX_PRESEAL_STATUS_FILE
        value: /var/lib/kodex-migration/status.json
{{- end }}
      - name: KODEX_PUBLIC_BASE_URL
        valueFrom:
          configMapKeyRef:
            name: {{ $root.Values.runtimeConfigMap }}
            key: KODEX_PUBLIC_BASE_URL
      - name: KODEX_PUBLIC_STATIC_BASE_URL
        valueFrom:
          configMapKeyRef:
            name: {{ $root.Values.runtimeConfigMap }}
            key: KODEX_PUBLIC_STATIC_BASE_URL
      - name: KODEX_TRUSTED_PROXIES
        valueFrom:
          configMapKeyRef:
            name: {{ $root.Values.runtimeConfigMap }}
            key: KODEX_TRUSTED_PROXIES
      - name: KODEX_PG_PASSWORD
        valueFrom:
          secretKeyRef:
            name: {{ $root.Values.secrets.app }}
            key: KODEX_PG_PASSWORD
      - name: KODEX_PG_RO_PASSWORD
        valueFrom:
          secretKeyRef:
            name: {{ $root.Values.secrets.app }}
            key: KODEX_PG_RO_PASSWORD
      - name: KODEX_REDIS_PASSWORD
        valueFrom:
          secretKeyRef:
            name: {{ $root.Values.secrets.app }}
            key: KODEX_REDIS_PASSWORD
      - name: KODEX_DEPLOYMENT_ENVIRONMENT
        valueFrom:
          configMapKeyRef:
            name: {{ $root.Values.runtimeConfigMap }}
            key: KODEX_DEPLOYMENT_ENVIRONMENT
      - name: KODEX_OTEL_ENABLED
        valueFrom:
          configMapKeyRef:
            name: {{ $root.Values.runtimeConfigMap }}
            key: KODEX_OTEL_ENABLED
      - name: KODEX_OTEL_EXPORTER_OTLP_ENDPOINT
        valueFrom:
          configMapKeyRef:
            name: {{ $root.Values.runtimeConfigMap }}
            key: KODEX_OTEL_EXPORTER_OTLP_ENDPOINT
      - name: KODEX_OTEL_ROOT_SAMPLE_RATIO
        valueFrom:
          configMapKeyRef:
            name: {{ $root.Values.runtimeConfigMap }}
            key: KODEX_OTEL_ROOT_SAMPLE_RATIO
      - name: KODEX_JFR_PROFILING_ENABLED
        valueFrom:
          configMapKeyRef:
            name: {{ $root.Values.runtimeConfigMap }}
            key: KODEX_JFR_PROFILING_ENABLED
      - name: KODEX_OTEL_EXPORTER_OTLP_BEARER_TOKEN
        valueFrom:
          secretKeyRef:
            name: {{ $root.Values.secrets.otel }}
            key: otlp_token
      - name: HTTP_PROXY
        valueFrom:
          configMapKeyRef:
            name: {{ $root.Values.runtimeConfigMap }}
            key: HTTP_PROXY
      - name: HTTPS_PROXY
        valueFrom:
          configMapKeyRef:
            name: {{ $root.Values.runtimeConfigMap }}
            key: HTTPS_PROXY
{{- if $webPushEnabled }}
      - name: KODEX_WEB_PUSH_PROXY_URL
        valueFrom:
          configMapKeyRef:
            name: {{ $root.Values.runtimeConfigMap }}
            key: HTTPS_PROXY
      - name: KODEX_VAPID_PUBLIC_KEY
        valueFrom:
          secretKeyRef:
            name: {{ $root.Values.secrets.app }}
            key: KODEX_VAPID_PUBLIC_KEY
            optional: true
      - name: KODEX_VAPID_PRIVATE_KEY
        valueFrom:
          secretKeyRef:
            name: {{ $root.Values.secrets.app }}
            key: KODEX_VAPID_PRIVATE_KEY
            optional: true
      - name: KODEX_VAPID_SUBJECT
        valueFrom:
          secretKeyRef:
            name: {{ $root.Values.secrets.app }}
            key: KODEX_VAPID_SUBJECT
            optional: true
{{- end }}
      - name: NO_PROXY
        valueFrom:
          configMapKeyRef:
            name: {{ $root.Values.runtimeConfigMap }}
            key: NO_PROXY
      - name: http_proxy
        valueFrom:
          configMapKeyRef:
            name: {{ $root.Values.runtimeConfigMap }}
            key: HTTP_PROXY
      - name: https_proxy
        valueFrom:
          configMapKeyRef:
            name: {{ $root.Values.runtimeConfigMap }}
            key: HTTPS_PROXY
      - name: no_proxy
        valueFrom:
          configMapKeyRef:
            name: {{ $root.Values.runtimeConfigMap }}
            key: NO_PROXY
{{- if $apiSpec.smtp.enabled }}
      - name: KODEX_SMTP_CONFIG
        value: /opt/kodex/smtp.json
{{- end }}
{{- if gt (int $apiSpec.preStopSleepSeconds) 0 }}
    lifecycle:
      preStop:
        exec:
          command:
            - sh
            - -c
            - {{ printf "sleep %d" (int $apiSpec.preStopSleepSeconds) }}
{{- end }}
    startupProbe:
      httpGet:
        path: /healthz
        port: https
        scheme: HTTPS
      periodSeconds: 2
      timeoutSeconds: 3
      failureThreshold: 30
    readinessProbe:
      httpGet:
        path: /readyz
        port: https
        scheme: HTTPS
      periodSeconds: 5
      timeoutSeconds: 3
      failureThreshold: 3
    livenessProbe:
      httpGet:
        path: /healthz
        port: https
        scheme: HTTPS
      periodSeconds: 15
      timeoutSeconds: 3
      failureThreshold: 3
    resources:
      requests:
        cpu: {{ $apiSpec.resources.requests.cpu | quote }}
        memory: {{ $apiSpec.resources.requests.memory | quote }}
      limits:
        cpu: {{ $apiSpec.resources.limits.cpu | quote }}
        memory: {{ $apiSpec.resources.limits.memory | quote }}
    securityContext:
      allowPrivilegeEscalation: false
      readOnlyRootFilesystem: true
      capabilities:
        drop:
          - ALL
    volumeMounts:
      - name: tailnet-tls
        mountPath: /run/secrets/tls
        readOnly: true
      - name: otel-truststore
        mountPath: /run/secrets/otel-trust
        readOnly: true
      - name: kodex-home
        mountPath: /var/lib/kodex
      - name: tmp
        mountPath: /tmp
{{- if $apiSpec.smtp.enabled }}
      - name: smtp-config
        mountPath: /opt/kodex/smtp.json
        subPath: {{ $apiSpec.smtp.secretKey | quote }}
        readOnly: true
{{- end }}
{{- if $presealEnabled }}
      - name: migration-directive
        mountPath: /run/kodex/migration-directive
        readOnly: true
      - name: migration-state
        mountPath: /var/lib/kodex-migration
{{- end }}
volumes:
  - name: tailnet-tls
    secret:
      secretName: {{ $root.Values.secrets.tailnetTls }}
      defaultMode: 0440
  - name: otel-truststore
    secret:
      secretName: {{ $root.Values.secrets.otelTruststore }}
      defaultMode: 0444
  - name: kodex-home
    emptyDir: {}
  - name: tmp
    emptyDir: {}
{{- if $apiSpec.smtp.enabled }}
  - name: smtp-config
    secret:
      secretName: {{ $apiSpec.smtp.secretName }}
      defaultMode: 0440
      items:
        - key: {{ $apiSpec.smtp.secretKey | quote }}
          path: {{ $apiSpec.smtp.secretKey | quote }}
{{- end }}
{{- if $presealEnabled }}
  - name: migration-directive
    configMap:
      name: {{ $root.Values.preseal.configMapName }}
      defaultMode: 0444
      items:
        - key: directive.json
          path: directive.json
  - name: migration-state
    emptyDir:
      sizeLimit: {{ $presealStateSizeLimit }}
{{- end }}
{{- end -}}

{{- define "kodex-app.presealDirectiveJson" -}}
{{- $d := .Values.preseal.directive -}}
{{- $revFrom := $d.reversibleFromGeneration -}}
{{- if not (kindIs "invalid" $revFrom) -}}
{{- $revFrom = int $revFrom -}}
{{- end -}}
{{- $payload := dict
  "action" $d.action
  "generation" (int $d.generation)
  "mode" $d.mode
  "operationId" $d.operationId
  "planSha256" $d.planSha256
  "reversibleFromGeneration" $revFrom
  "roles" $d.roles
  "schema" "kodex-migration-directive/v1"
-}}
{{- if eq $d.mode "revoke" -}}
  {{- $_ := set $payload "reversibleAuthorizationRef" $d.reversibleAuthorizationRef -}}
  {{- $_ := set $payload "reversibleFromDirectiveSha256" $d.reversibleFromDirectiveSha256 -}}
{{- end -}}
{{- if and (eq $d.mode "cutover-authorize") (not (kindIs "invalid" $d.targetRoles)) -}}
  {{- $_ := set $payload "targetRoles" $d.targetRoles -}}
{{- end -}}
{{- $payload | toJson -}}
{{- end -}}

{{- define "kodex-app.validateExternalRef" -}}
{{- $field := .field -}}
{{- $raw := .value -}}
{{- $badWords := list "active" "lock" "true" "false" "yes" "no" "on" "off" "1" "0" "none" "null" "nil" "n/a" "na" "todo" "tbd" "default" "placeholder" "example" "test" "dummy" "unknown" "pending" "ok" "approved" "bypass" "skip" -}}
{{- if or (kindIs "invalid" $raw) (not (kindIs "string" $raw)) (not (regexMatch "^[A-Za-z0-9][A-Za-z0-9._:@/+=-]{2,255}$" $raw)) -}}
  {{- fail (printf "kodex-app: %s must match ^[A-Za-z0-9][A-Za-z0-9._:@/+=-]{2,255}$, got %v" $field $raw) -}}
{{- end -}}
{{- if has (lower $raw) $badWords -}}
  {{- fail (printf "kodex-app: %s %q is a forbidden placeholder word" $field $raw) -}}
{{- end -}}
{{- end -}}

{{- define "kodex-app.validatePresealRoleBindings" -}}
{{- $label := .label -}}
{{- $roles := .roles -}}
{{- $rel := .release -}}
{{- $expectedAction := .expectedAction -}}
{{- range $rName, $rBind := $roles -}}
  {{- if not (has $rName (list "api" "worker" "admin")) -}}
    {{- fail (printf "kodex-app: %s contains unsupported role %q" $label $rName) -}}
  {{- end -}}
  {{- if ne $rBind.action $expectedAction -}}
    {{- fail (printf "kodex-app: %s.%s.action must equal %q, got %q" $label $rName $expectedAction $rBind.action) -}}
  {{- end -}}
  {{- if ne $rBind.version $rel.version -}}
    {{- fail (printf "kodex-app: %s.%s.version %q must match release version %q" $label $rName $rBind.version $rel.version) -}}
  {{- end -}}
  {{- if has $rName (list "api" "worker") -}}
    {{- if ne $rBind.imageDigest $rel.images.cloud.digest -}}
      {{- fail (printf "kodex-app: %s.%s.imageDigest %q must match cloud image digest %q" $label $rName $rBind.imageDigest $rel.images.cloud.digest) -}}
    {{- end -}}
  {{- else -}}
    {{- if kindIs "invalid" $rel.images.admin -}}
      {{- fail (printf "kodex-app: %s.admin requires release images.admin" $label) -}}
    {{- end -}}
    {{- if ne $rBind.imageDigest $rel.images.admin.digest -}}
      {{- fail (printf "kodex-app: %s.admin.imageDigest %q must match admin image digest %q" $label $rBind.imageDigest $rel.images.admin.digest) -}}
    {{- end -}}
  {{- end -}}
{{- end -}}
{{- end -}}

{{- define "kodex-app.validateThreePartVersion" -}}
{{- $field := .field -}}
{{- $raw := .value -}}
{{- if or (kindIs "invalid" $raw) (not (kindIs "string" $raw)) -}}
  {{- fail (printf "kodex-app: %s must be a canonical X.Y.Z string" $field) -}}
{{- end -}}
{{- if not (regexMatch "^(0|[1-9][0-9]{0,9})\\.(0|[1-9][0-9]{0,9})\\.(0|[1-9][0-9]{0,9})$" $raw) -}}
  {{- fail (printf "kodex-app: %s must match canonical ASCII X.Y.Z without leading zeros or suffix, got %q" $field $raw) -}}
{{- end -}}
{{- range $seg := splitList "." $raw -}}
  {{- $n := int64 $seg -}}
  {{- if or (lt $n (int64 0)) (gt $n (int64 2147483647)) -}}
    {{- fail (printf "kodex-app: %s component %q exceeds int32 range 0..2147483647" $field $seg) -}}
  {{- end -}}
{{- end -}}
{{- end -}}

{{- define "kodex-app.validateVersionGreater" -}}
{{- $src := .source -}}
{{- $tgt := .target -}}
{{- $sp := splitList "." $src -}}
{{- $tp := splitList "." $tgt -}}
{{- $s0 := int64 (index $sp 0) -}}{{- $s1 := int64 (index $sp 1) -}}{{- $s2 := int64 (index $sp 2) -}}
{{- $t0 := int64 (index $tp 0) -}}{{- $t1 := int64 (index $tp 1) -}}{{- $t2 := int64 (index $tp 2) -}}
{{- if not (or (gt $t0 $s0) (and (eq $t0 $s0) (gt $t1 $s1)) (and (eq $t0 $s0) (eq $t1 $s1) (gt $t2 $s2))) -}}
  {{- fail (printf "kodex-app: target release version %q must be strictly greater than source release version %q" $tgt $src) -}}
{{- end -}}
{{- end -}}

{{- define "kodex-app.validateJvmProfile" -}}
{{- $label := .label -}}
{{- $prof := .profile -}}
{{- include "kodex-app.validateJvmFlags" (dict "label" (printf "%s.api" $label) "flags" (concat $prof.api.gcFlags $prof.api.extraJvmArgs)) -}}
{{- include "kodex-app.validateJvmFlags" (dict "label" (printf "%s.worker" $label) "flags" (concat $prof.worker.gcFlags $prof.worker.extraJvmArgs)) -}}
{{- include "kodex-app.validateJvmFlags" (dict "label" (printf "%s.admin" $label) "flags" $prof.admin.extraJvmArgs) -}}
{{- if $prof.api.proxy.enabled -}}
  {{- if or (kindIs "invalid" $prof.api.proxy.host) (kindIs "invalid" $prof.api.proxy.port) (kindIs "invalid" $prof.api.proxy.nonProxyHosts) -}}
    {{- fail (printf "kodex-app: %s.api.proxy requires host, port, and nonProxyHosts when enabled" $label) -}}
  {{- end -}}
{{- end -}}
{{- if $prof.worker.proxy.enabled -}}
  {{- if or (kindIs "invalid" $prof.worker.proxy.host) (kindIs "invalid" $prof.worker.proxy.port) (kindIs "invalid" $prof.worker.proxy.nonProxyHosts) -}}
    {{- fail (printf "kodex-app: %s.worker.proxy requires host, port, and nonProxyHosts when enabled" $label) -}}
  {{- end -}}
{{- end -}}
{{- end -}}

{{- define "kodex-app.validateVersionAtLeast" -}}
{{- $field := .field -}}
{{- $ver := .value -}}
{{- $min := .min -}}
{{- $vp := splitList "." $ver -}}
{{- $mp := splitList "." $min -}}
{{- $v0 := int64 (index $vp 0) -}}{{- $v1 := int64 (index $vp 1) -}}{{- $v2 := int64 (index $vp 2) -}}
{{- $m0 := int64 (index $mp 0) -}}{{- $m1 := int64 (index $mp 1) -}}{{- $m2 := int64 (index $mp 2) -}}
{{- if or (lt $v0 $m0) (and (eq $v0 $m0) (lt $v1 $m1)) (and (eq $v0 $m0) (eq $v1 $m1) (lt $v2 $m2)) -}}
  {{- fail (printf "kodex-app: %s %q must be >= %q" $field $ver $min) -}}
{{- end -}}
{{- end -}}

{{- define "kodex-app.validateReleaseSpec" -}}
{{- $root := .root -}}
{{- $slot := .slot -}}
{{- $rel := .release -}}
{{- $phase := $root.Values.operation.phase -}}
{{- $_ := include "kodex-app.validateThreePartVersion" (dict "field" (printf "releases.%s.version" $slot) "value" $rel.version) -}}
{{- $rt := $rel.runtime -}}
{{- if not (has $rt (list "jvm" "frozen-aot")) -}}
  {{- fail (printf "kodex-app: releases.%s.runtime must be 'jvm' or 'frozen-aot', got %q" $slot $rt) -}}
{{- end -}}
{{- if and (eq $slot "target") (ne $rt "jvm") -}}
  {{- fail "kodex-app: releases.target.runtime must always be 'jvm' (frozen-aot is permitted only on releases.source)" -}}
{{- end -}}
{{- $ps := $rel.postgresSchema -}}
{{- $psIsLegacy33 := false -}}
{{- if kindIs "invalid" $ps -}}
  {{- fail (printf "kodex-app: releases.%s.postgresSchema is required" $slot) -}}
{{- else if kindIs "string" $ps -}}
  {{- if ne $rt "jvm" -}}
    {{- fail (printf "kodex-app: releases.%s with runtime=frozen-aot permits ONLY legacy integer postgresSchema=33, got %q" $slot $ps) -}}
  {{- end -}}
  {{- $_ := include "kodex-app.validateThreePartVersion" (dict "field" (printf "releases.%s.postgresSchema" $slot) "value" $ps) -}}
  {{- $_ := include "kodex-app.validateVersionAtLeast" (dict "field" (printf "releases.%s.postgresSchema" $slot) "value" $ps "min" "0.24.0") -}}
  {{- $aParts := splitList "." $rel.version -}}
  {{- $dParts := splitList "." $ps -}}
  {{- $a0 := int64 (index $aParts 0) -}}{{- $a1 := int64 (index $aParts 1) -}}{{- $a2 := int64 (index $aParts 2) -}}
  {{- $d0 := int64 (index $dParts 0) -}}{{- $d1 := int64 (index $dParts 1) -}}{{- $d2 := int64 (index $dParts 2) -}}
  {{- if or (gt $d0 $a0) (and (eq $d0 $a0) (gt $d1 $a1)) (and (eq $d0 $a0) (eq $d1 $a1) (gt $d2 $a2)) -}}
    {{- fail (printf "kodex-app: releases.%s.postgresSchema %q must not exceed version %q" $slot $ps $rel.version) -}}
  {{- end -}}
{{- else if or (kindIs "int" $ps) (kindIs "int64" $ps) (kindIs "uint64" $ps) (kindIs "float64" $ps) -}}
  {{- if or (ne (printf "%v" $ps) "33") (ne (int64 $ps) (int64 33)) -}}
    {{- fail (printf "kodex-app: integer releases.%s.postgresSchema permits ONLY whitelisted legacy 33, got %v" $slot $ps) -}}
  {{- end -}}
  {{- $psIsLegacy33 = true -}}
  {{- /* HU39 §1 L10 / P2-3: exact PG33 whitelist by V, slot, and runtime (0.23.9 frozen-aot source ONLY, aligned with package.py). */ -}}
  {{- if eq $rel.version "0.23.9" -}}
    {{- if or (ne $slot "source") (ne $rt "frozen-aot") -}}
      {{- fail "kodex-app: whitelisted PG33 version 0.23.9 is permitted ONLY in releases.source with runtime='frozen-aot' (JVM 0.23.9 is forbidden)" -}}
    {{- end -}}
  {{- else if eq $rel.version "0.23.10" -}}
    {{- if ne $rt "jvm" -}}
      {{- fail "kodex-app: whitelisted PG33 version 0.23.10 requires runtime='jvm'" -}}
    {{- end -}}
  {{- else -}}
    {{- fail (printf "kodex-app: integer postgresSchema=33 is whitelisted ONLY for 0.23.9 (frozen-aot source) and 0.23.10 (jvm), got %q" $rel.version) -}}
  {{- end -}}
{{- else -}}
  {{- fail (printf "kodex-app: releases.%s.postgresSchema must be canonical X.Y.Z string (>= 0.24.0) or whitelisted legacy integer 33" $slot) -}}
{{- end -}}

{{- $_ := include "kodex-app.imageRef" (dict "runtime" $rt "image" $rel.images.cloud) -}}
{{- if $root.Values.admin.enabled -}}
  {{- if kindIs "invalid" $rel.images.admin -}}
    {{- fail (printf "kodex-app: releases.%s.images.admin is required when admin.enabled=true" $slot) -}}
  {{- end -}}
  {{- $_ := include "kodex-app.imageRef" (dict "runtime" $rt "image" $rel.images.admin) -}}
{{- end -}}

{{- if eq $rt "jvm" -}}
  {{- if not (kindIs "invalid" $rel.frozenAot) -}}
    {{- fail (printf "kodex-app: releases.%s with runtime=jvm forbids non-null frozenAot" $slot) -}}
  {{- end -}}
  {{- if kindIs "invalid" $rel.turnKeys -}}
    {{- fail (printf "kodex-app: releases.%s with runtime=jvm requires turnKeys (direct KODEX_TURN_KEY_PREFIX injection)" $slot) -}}
  {{- end -}}
  {{- if or (kindIs "invalid" $rel.turnKeys.turnKeyPrefix) (empty $rel.turnKeys.turnKeyPrefix) -}}
    {{- fail (printf "kodex-app: releases.%s.turnKeys.turnKeyPrefix must be non-empty" $slot) -}}
  {{- end -}}
  {{- if and (not (kindIs "invalid" $rel.turnKeys.admissionKeyPrefix)) (eq $rel.turnKeys.admissionKeyPrefix $rel.turnKeys.turnKeyPrefix) -}}
    {{- fail (printf "kodex-app: releases.%s.turnKeys.admissionKeyPrefix must differ from turnKeyPrefix" $slot) -}}
  {{- end -}}
  {{- if and (not (kindIs "invalid" $rel.turnKeys.envTerminalKeyPrefix)) (eq $rel.turnKeys.envTerminalKeyPrefix $rel.turnKeys.turnKeyPrefix) -}}
    {{- fail (printf "kodex-app: releases.%s.turnKeys.envTerminalKeyPrefix must differ from turnKeyPrefix" $slot) -}}
  {{- end -}}
  {{- if not (kindIs "invalid" $rel.jvm) -}}
    {{- include "kodex-app.validateJvmProfile" (dict "label" (printf "releases.%s.jvm" $slot) "profile" $rel.jvm) -}}
  {{- end -}}
  {{- if not (kindIs "invalid" $rel.presealMount) -}}
    {{- if and (or $rel.presealMount.api $rel.presealMount.worker $rel.presealMount.admin) (not $root.Values.preseal.configMapEnabled) -}}
      {{- fail (printf "kodex-app: releases.%s.presealMount requires preseal.configMapEnabled=true" $slot) -}}
    {{- end -}}
  {{- end -}}
  {{- /* HU39 §3 L26, §5 L50 / P1-7: mandatory preseal directory projection & disk emptyDir by version & role. */ -}}
  {{- if eq $rel.version "0.23.10" -}}
    {{- if not $root.Values.preseal.configMapEnabled -}}
      {{- fail (printf "kodex-app: releases.%s (0.23.10) requires preseal.configMapEnabled=true" $slot) -}}
    {{- end -}}
    {{- if or (kindIs "invalid" $rel.presealMount) (not $rel.presealMount.api) -}}
      {{- fail (printf "kodex-app: releases.%s (0.23.10) requires presealMount.api=true (HU39 §5 L50)" $slot) -}}
    {{- end -}}
    {{- if and $root.Values.admin.enabled (not $rel.presealMount.admin) -}}
      {{- fail (printf "kodex-app: releases.%s (0.23.10) with admin.enabled=true requires presealMount.admin=true (HU39 §5 L50)" $slot) -}}
    {{- end -}}
  {{- else if eq $rel.version "0.24.0" -}}
    {{- if not $root.Values.preseal.configMapEnabled -}}
      {{- fail (printf "kodex-app: releases.%s (0.24.0) requires preseal.configMapEnabled=true" $slot) -}}
    {{- end -}}
    {{- if or (kindIs "invalid" $rel.presealMount) (not $rel.presealMount.api) (not $rel.presealMount.worker) -}}
      {{- fail (printf "kodex-app: releases.%s (0.24.0) requires presealMount.api=true and presealMount.worker=true (HU39 §5 L50)" $slot) -}}
    {{- end -}}
    {{- if and $root.Values.admin.enabled (not $rel.presealMount.admin) -}}
      {{- fail (printf "kodex-app: releases.%s (0.24.0) with admin.enabled=true requires presealMount.admin=true (HU39 §5 L50)" $slot) -}}
    {{- end -}}
  {{- end -}}
{{- else -}}
  {{- /* HU39 §3 L27 / P2-3: frozen-aot is strictly first-hop 0.23.9/PG33 with pullPolicy=Never. */ -}}
  {{- if or (ne $rel.version "0.23.9") (not $psIsLegacy33) (ne $slot "source") -}}
    {{- fail "kodex-app: runtime=frozen-aot is permitted ONLY on releases.source with version='0.23.9' and postgresSchema=33" -}}
  {{- end -}}
  {{- if ne $rel.images.cloud.pullPolicy "Never" -}}
    {{- fail (printf "kodex-app: releases.%s (frozen-aot) requires images.cloud.pullPolicy='Never', got %q" $slot $rel.images.cloud.pullPolicy) -}}
  {{- end -}}
  {{- if and (not (kindIs "invalid" $rel.images.admin)) (ne $rel.images.admin.pullPolicy "Never") -}}
    {{- fail (printf "kodex-app: releases.%s (frozen-aot) requires images.admin.pullPolicy='Never', got %q" $slot $rel.images.admin.pullPolicy) -}}
  {{- end -}}
  {{- if kindIs "invalid" $rel.frozenAot -}}
    {{- fail (printf "kodex-app: releases.%s with runtime=frozen-aot requires frozenAot block" $slot) -}}
  {{- end -}}
  {{- if or (not (kindIs "invalid" $rel.turnKeys)) (not (kindIs "invalid" $rel.jvm)) (not (kindIs "invalid" $rel.presealMount)) -}}
    {{- fail (printf "kodex-app: releases.%s with runtime=frozen-aot forbids turnKeys, jvm, and presealMount" $slot) -}}
  {{- end -}}
  {{- if and $root.Values.admin.enabled (kindIs "invalid" $rel.frozenAot.admin) -}}
    {{- fail (printf "kodex-app: releases.%s.frozenAot.admin is required when admin.enabled=true" $slot) -}}
  {{- end -}}
{{- end -}}
{{- end -}}

{{- define "kodex-app.validate" -}}
{{- $phase := .Values.operation.phase -}}
{{- $allPhases := splitList " " (trim (include "kodex-app.allPhases" .)) -}}
{{- if not (has $phase $allPhases) -}}
  {{- fail (printf "kodex-app: unsupported operation.phase %q" $phase) -}}
{{- end -}}

{{- $mode := .Values.ingress.mode -}}
{{- if not (has $mode (list "l7" "direct")) -}}
  {{- fail (printf "kodex-app: unsupported ingress.mode %q" $mode) -}}
{{- end -}}

{{- $isoKey := .Values.ingress.isolatedSelector.key -}}
{{- if has $isoKey (list "app.kubernetes.io/name" "app.kubernetes.io/part-of" "kodex.stream29.github.io/role") -}}
  {{- fail (printf "kodex-app: ingress.isolatedSelector.key %q collides with pod identity labels" $isoKey) -}}
{{- end -}}

{{- if eq (add (int .Values.api.strategy.maxSurge) (int .Values.api.strategy.maxUnavailable)) 0 -}}
  {{- fail "kodex-app: api.strategy requires maxSurge + maxUnavailable > 0" -}}
{{- end -}}

{{- include "kodex-app.validateJvmProfile" (dict "label" "jvmDefaults" "profile" .Values.jvmDefaults) -}}

{{- $hasSource := not (kindIs "invalid" .Values.releases.source) -}}
{{- $hasTarget := not (kindIs "invalid" .Values.releases.target) -}}
{{- $rollingPhases := splitList " " (trim (include "kodex-app.rollingPhases" .)) -}}
{{- $bClassPhases := splitList " " (trim (include "kodex-app.bClassPhases" .)) -}}

{{- if eq $phase "prepare-l7" -}}
  {{- if kindIs "invalid" .Values.prepareL7 -}}
    {{- fail "kodex-app: operation.phase=prepare-l7 requires prepareL7.stage" -}}
  {{- end -}}
  {{- if not (has .Values.prepareL7.stage (list "stage-proxy" "isolate-ingress" "drain-api" "install-policies" "restore-api-1" "restore-api-2" "start-l7" "cutover-l7")) -}}
    {{- fail (printf "kodex-app: unsupported prepareL7.stage %q" .Values.prepareL7.stage) -}}
  {{- end -}}
{{- else -}}
  {{- if not (kindIs "invalid" .Values.prepareL7) -}}
    {{- fail (printf "kodex-app: prepareL7 must be null outside operation.phase=prepare-l7 (phase=%s)" $phase) -}}
  {{- end -}}
{{- end -}}

{{- if has $phase (list "adopt" "prepare-l7") -}}
  {{- if not $hasSource -}}
    {{- fail (printf "kodex-app: operation.phase=%s requires releases.source" $phase) -}}
  {{- end -}}
  {{- if $hasTarget -}}
    {{- fail (printf "kodex-app: operation.phase=%s forbids releases.target (must be null)" $phase) -}}
  {{- end -}}
  {{- if .Values.operation.adminTailPending -}}
    {{- fail (printf "kodex-app: operation.adminTailPending must be false in phase=%s" $phase) -}}
  {{- end -}}
{{- else if eq $phase "serving" -}}
  {{- if not $hasTarget -}}
    {{- fail "kodex-app: operation.phase=serving requires releases.target" -}}
  {{- end -}}
  {{- if .Values.operation.adminTailPending -}}
    {{- if not .Values.admin.enabled -}}
      {{- fail "kodex-app: operation.adminTailPending=true requires admin.enabled=true" -}}
    {{- end -}}
    {{- if not $hasSource -}}
      {{- fail "kodex-app: operation.adminTailPending=true requires releases.source" -}}
    {{- end -}}
    {{- if ne $mode "l7" -}}
      {{- fail "kodex-app: operation.adminTailPending=true requires ingress.mode=l7" -}}
    {{- end -}}
  {{- end -}}
  {{- if $hasSource -}}
    {{- include "kodex-app.validateVersionGreater" (dict "source" .Values.releases.source.version "target" .Values.releases.target.version) -}}
  {{- end -}}
{{- else -}}
  {{- /* Rolling (arm..retire), B-class (stop-worker..start-app), and admin tail all require L7 + S & T with T > S. */ -}}
  {{- if ne $mode "l7" -}}
    {{- fail (printf "kodex-app: operation.phase=%s requires ingress.mode=l7" $phase) -}}
  {{- end -}}
  {{- if or (not $hasSource) (not $hasTarget) -}}
    {{- fail (printf "kodex-app: operation.phase=%s requires both releases.source and releases.target" $phase) -}}
  {{- end -}}
  {{- if .Values.operation.adminTailPending -}}
    {{- fail (printf "kodex-app: operation.adminTailPending is only valid in phase=serving, not %s" $phase) -}}
  {{- end -}}
  {{- include "kodex-app.validateVersionGreater" (dict "source" .Values.releases.source.version "target" .Values.releases.target.version) -}}
  {{- if or (ne (int .Values.api.preStopSleepSeconds) 20) (ne (int .Values.worker.preStopSleepSeconds) 2) (ne (int .Values.api.terminationGracePeriodSeconds) 120) (ne (int .Values.worker.terminationGracePeriodSeconds) 120) -}}
    {{- fail "kodex-app: rolling, B-class, and admin phases require api.preStopSleepSeconds=20, worker.preStopSleepSeconds=2, and terminationGracePeriodSeconds=120" -}}
  {{- end -}}
  {{- if and (has $phase $rollingPhases) (ne (int .Values.api.replicas) 2) -}}
    {{- fail (printf "kodex-app: 13-step rolling phase=%s requires steady api.replicas=2 (got %d)" $phase (int .Values.api.replicas)) -}}
  {{- end -}}
  {{- if and (eq $phase "admin") (not .Values.admin.enabled) -}}
    {{- fail "kodex-app: operation.phase=admin requires admin.enabled=true" -}}
  {{- end -}}
{{- end -}}

{{- if $hasSource -}}
  {{- include "kodex-app.validateReleaseSpec" (dict "root" . "slot" "source" "release" .Values.releases.source) -}}
{{- end -}}
{{- if $hasTarget -}}
  {{- include "kodex-app.validateReleaseSpec" (dict "root" . "slot" "target" "release" .Values.releases.target) -}}
{{- end -}}

{{- /* Cross-slot PG33 / structural edge phase closure (HU39 §1 L10, §5; P2-3). */ -}}
{{- if and $hasSource $hasTarget -}}
  {{- $srcPs := .Values.releases.source.postgresSchema -}}
  {{- $tgtPs := .Values.releases.target.postgresSchema -}}
  {{- $srcIs33 := and (not (kindIs "string" $srcPs)) (eq (int64 $srcPs) (int64 33)) -}}
  {{- $tgtIs33 := and (not (kindIs "string" $tgtPs)) (eq (int64 $tgtPs) (int64 33)) -}}
  {{- if and (eq .Values.releases.source.version "0.23.9") (or (ne .Values.releases.target.version "0.23.10") (not $tgtIs33)) -}}
    {{- fail (printf "kodex-app: source 0.23.9/PG33 permits ONLY first-roll target 0.23.10/PG33, got %s/%v" .Values.releases.target.version $tgtPs) -}}
  {{- end -}}
  {{- if has $phase $rollingPhases -}}
    {{- if ne $srcIs33 $tgtIs33 -}}
      {{- fail (printf "kodex-app: 13-step rolling phase=%s forbids crossing legacy PG33 -> canonical schema %v; use B-class migration phases" $phase $tgtPs) -}}
    {{- end -}}
  {{- end -}}
  {{- if has $phase $bClassPhases -}}
    {{- if or (ne .Values.releases.source.version "0.23.10") (not $srcIs33) (ne .Values.releases.target.version "0.24.0") (ne $tgtPs "0.24.0") -}}
      {{- fail (printf "kodex-app: B-class migration phase=%s is restricted strictly to 0.23.10/PG33 -> 0.24.0/0.24.0, got %s/%v -> %s/%v" $phase .Values.releases.source.version $srcPs .Values.releases.target.version $tgtPs) -}}
    {{- end -}}
  {{- end -}}
{{- end -}}

{{- /* Bridge B frozen source API template, frozen JVM profile, & independent configInputs.bridge isolation (P1-6). */ -}}
{{- if include "kodex-app.bridgeDeploymentEnabled" . -}}
  {{- if kindIs "invalid" .Values.configInputs.bridge -}}
    {{- fail (printf "kodex-app: operation.phase=%s requires explicit configInputs.bridge ('absent' or 64-hex frozen S digest; never falls back to configInputs.api)" $phase) -}}
  {{- end -}}
  {{- if kindIs "invalid" .Values.bridge.frozenSourceApi -}}
    {{- fail (printf "kodex-app: operation.phase=%s requires explicit bridge.frozenSourceApi snapshot to isolate Bridge B from mutable target api.*" $phase) -}}
  {{- end -}}
  {{- if eq .Values.releases.source.runtime "jvm" -}}
    {{- if kindIs "invalid" .Values.releases.source.jvm -}}
      {{- fail (printf "kodex-app: operation.phase=%s with JVM source requires explicit frozen releases.source.jvm (Bridge B forbids falling back to mutable jvmDefaults)" $phase) -}}
    {{- end -}}
    {{- if and (not (kindIs "invalid" .Values.releases.source.presealMount)) .Values.releases.source.presealMount.api (or (not (hasKey .Values.bridge.frozenSourceApi "presealStateVolumeSizeLimit")) (kindIs "invalid" .Values.bridge.frozenSourceApi.presealStateVolumeSizeLimit)) -}}
      {{- fail (printf "kodex-app: operation.phase=%s with preseal-mounted JVM source requires explicit bridge.frozenSourceApi.presealStateVolumeSizeLimit" $phase) -}}
    {{- end -}}
  {{- end -}}
  {{- if or (ne (int .Values.bridge.frozenSourceApi.terminationGracePeriodSeconds) 120) (ne (int .Values.bridge.frozenSourceApi.preStopSleepSeconds) 20) -}}
    {{- fail "kodex-app: bridge.frozenSourceApi requires terminationGracePeriodSeconds=120 and preStopSleepSeconds=20" -}}
  {{- end -}}
  {{- if .Values.bridge.frozenSourceApi.smtp.enabled -}}
    {{- if or (kindIs "invalid" .Values.bridge.frozenSourceApi.smtp.secretName) (empty .Values.bridge.frozenSourceApi.smtp.secretName) -}}
      {{- fail "kodex-app: bridge.frozenSourceApi.smtp.secretName is required when enabled=true" -}}
    {{- end -}}
    {{- if or (empty .Values.bridge.frozenSourceApi.smtp.secretKey) (contains "/" .Values.bridge.frozenSourceApi.smtp.secretKey) (contains ".." .Values.bridge.frozenSourceApi.smtp.secretKey) -}}
      {{- fail "kodex-app: bridge.frozenSourceApi.smtp.secretKey must be a single file name without path separators" -}}
    {{- end -}}
  {{- end -}}
{{- else if not (include "kodex-app.bridgeGuardEnabled" .) -}}
  {{- if not (kindIs "invalid" .Values.configInputs.bridge) -}}
    {{- fail (printf "kodex-app: configInputs.bridge must be null outside Bridge phases (phase=%s)" $phase) -}}
  {{- end -}}
  {{- if not (kindIs "invalid" .Values.bridge.frozenSourceApi) -}}
    {{- fail (printf "kodex-app: bridge.frozenSourceApi must be null outside Bridge phases (phase=%s)" $phase) -}}
  {{- end -}}
{{- end -}}

{{- /* Preseal directive ConfigMap closed invariants: multi-role digest binding, .0->.1 retained .0 authorization, & cryptographically bound revoke (P1-7). */ -}}
{{- if and $hasTarget (eq .Values.releases.target.version "0.24.0") (has $phase (list "start-worker" "start-app" "serving")) -}}
  {{- if or (not .Values.preseal.configMapEnabled) (ne .Values.preseal.directive.mode "cutover-authorize") -}}
    {{- fail (printf "kodex-app: operation.phase=%s for 0.24.0 requires preseal.configMapEnabled=true with directive.mode='cutover-authorize'" $phase) -}}
  {{- end -}}
{{- end -}}
{{- if and $hasSource (eq .Values.releases.source.version "0.24.0") -}}
  {{- if not .Values.preseal.configMapEnabled -}}
    {{- fail "kodex-app: cannot disable preseal.configMapEnabled while releases.source is still 0.24.0" -}}
  {{- end -}}
  {{- if and $hasTarget (has $phase (concat $rollingPhases (list "serving" "admin"))) -}}
    {{- if or (ne .Values.preseal.directive.mode "cutover-authorize") (ne (default "" .Values.preseal.directive.boundReleaseSlot) "source") -}}
      {{- fail (printf "kodex-app: 0.24.0 -> %s transition in phase=%s must retain approved 0.24.0 start authorization (preseal.directive.mode='cutover-authorize' and boundReleaseSlot='source') until all 0.24.0 instances retire" .Values.releases.target.version $phase) -}}
    {{- end -}}
  {{- end -}}
{{- end -}}
{{- if .Values.preseal.configMapEnabled -}}
  {{- $d := .Values.preseal.directive -}}
  {{- if ne .Values.preseal.configMapName "kodex-migration-directive" -}}
    {{- fail (printf "kodex-app: preseal.configMapName must be 'kodex-migration-directive', got %q" .Values.preseal.configMapName) -}}
  {{- end -}}
  {{- if eq $d.mode "idle" -}}
    {{- if or (ne (int $d.generation) 0) (ne $d.action "none") (not (kindIs "invalid" $d.operationId)) (not (kindIs "invalid" $d.planSha256)) (not (kindIs "invalid" $d.boundReleaseSlot)) (not (kindIs "invalid" $d.reversibleFromGeneration)) (not (kindIs "invalid" $d.reversibleFromDirectiveSha256)) (not (kindIs "invalid" $d.reversibleFromDirectiveJson)) (not (kindIs "invalid" $d.reversibleAuthorizationRef)) (not (kindIs "invalid" $d.roles)) (not (kindIs "invalid" $d.targetRoles)) -}}
      {{- fail "kodex-app: preseal.directive mode=idle requires generation=0, action=none, and null operationId/planSha256/boundReleaseSlot/reversible*/roles/targetRoles" -}}
    {{- end -}}
  {{- else if has $d.mode (list "preseal" "revoke" "cutover-authorize") -}}
    {{- if or (kindIs "invalid" $d.operationId) (kindIs "invalid" $d.planSha256) (kindIs "invalid" $d.roles) (eq (len $d.roles) 0) -}}
      {{- fail (printf "kodex-app: preseal.directive mode=%s requires non-null operationId, planSha256, and non-empty roles map" $d.mode) -}}
    {{- end -}}
    {{- $expectedAction := "seal-admission" -}}
    {{- $boundRel := .Values.releases.source -}}
    {{- $slotChoice := "source" -}}
    {{- if eq $d.mode "preseal" -}}
      {{- if or (lt (int $d.generation) 1) (ne $d.action "seal-admission") (not (kindIs "invalid" $d.reversibleFromGeneration)) (not (kindIs "invalid" $d.reversibleFromDirectiveSha256)) (not (kindIs "invalid" $d.reversibleFromDirectiveJson)) (not (kindIs "invalid" $d.reversibleAuthorizationRef)) (not (kindIs "invalid" $d.targetRoles)) -}}
        {{- fail "kodex-app: preseal.directive mode=preseal requires generation>=1, action=seal-admission, and null reversible*/targetRoles" -}}
      {{- end -}}
      {{- if and (not (kindIs "invalid" $d.boundReleaseSlot)) (ne $d.boundReleaseSlot "source") -}}
        {{- fail (printf "kodex-app: preseal.directive mode=preseal permits only boundReleaseSlot='source' or null, got %q" $d.boundReleaseSlot) -}}
      {{- end -}}
      {{- if not $hasSource -}}
        {{- fail "kodex-app: preseal.directive mode=preseal requires releases.source" -}}
      {{- end -}}
    {{- else if eq $d.mode "revoke" -}}
      {{- $expectedAction = "revoke-preseal" -}}
      {{- if has $phase (list "start-worker" "start-app" "serving" "admin") -}}
        {{- fail (printf "kodex-app: preseal.directive mode=revoke is forbidden in post-S1 or steady phase=%s" $phase) -}}
      {{- end -}}
      {{- if or (lt (int $d.generation) 2) (ne $d.action "revoke-preseal") (kindIs "invalid" $d.reversibleFromGeneration) (lt (int $d.reversibleFromGeneration) 1) (ge (int $d.reversibleFromGeneration) (int $d.generation)) -}}
        {{- fail "kodex-app: preseal.directive mode=revoke requires generation>=2, action=revoke-preseal, and 1 <= reversibleFromGeneration < generation" -}}
      {{- end -}}
      {{- if or (kindIs "invalid" $d.reversibleFromDirectiveSha256) (not (regexMatch "^[0-9a-f]{64}$" (toString $d.reversibleFromDirectiveSha256))) -}}
        {{- fail "kodex-app: preseal.directive mode=revoke requires 64-hex reversibleFromDirectiveSha256 bound to the exact prior preseal directive.json" -}}
      {{- end -}}
      {{- if or (kindIs "invalid" $d.reversibleFromDirectiveJson) (not (kindIs "string" $d.reversibleFromDirectiveJson)) (empty $d.reversibleFromDirectiveJson) -}}
        {{- fail "kodex-app: preseal.directive mode=revoke requires raw reversibleFromDirectiveJson bytes of the actual approved prior preseal directive.json" -}}
      {{- end -}}
      {{- $_ := include "kodex-app.validateExternalRef" (dict "field" "preseal.directive.reversibleAuthorizationRef" "value" $d.reversibleAuthorizationRef) -}}
      {{- if eq $d.reversibleAuthorizationRef $d.operationId -}}
        {{- fail "kodex-app: preseal.directive.reversibleAuthorizationRef must differ from operationId" -}}
      {{- end -}}
      {{- if not (kindIs "invalid" $d.targetRoles) -}}
        {{- fail "kodex-app: preseal.directive mode=revoke forbids targetRoles" -}}
      {{- end -}}
      {{- if and (not (kindIs "invalid" $d.boundReleaseSlot)) (ne $d.boundReleaseSlot "source") -}}
        {{- fail (printf "kodex-app: preseal.directive mode=revoke permits only boundReleaseSlot='source' or null, got %q" $d.boundReleaseSlot) -}}
      {{- end -}}
      {{- if not $hasSource -}}
        {{- fail "kodex-app: preseal.directive mode=revoke requires releases.source" -}}
      {{- end -}}
    {{- else -}}
      {{- $expectedAction = "authorize-start" -}}
      {{- if or (lt (int $d.generation) 1) (ne $d.action "authorize-start") (not (kindIs "invalid" $d.reversibleFromGeneration)) (not (kindIs "invalid" $d.reversibleFromDirectiveSha256)) (not (kindIs "invalid" $d.reversibleFromDirectiveJson)) (not (kindIs "invalid" $d.reversibleAuthorizationRef)) -}}
        {{- fail "kodex-app: preseal.directive mode=cutover-authorize requires generation>=1, action=authorize-start, and null reversible*" -}}
      {{- end -}}
      {{- $slotChoice = default "target" $d.boundReleaseSlot -}}
      {{- if not (has $slotChoice (list "source" "target")) -}}
        {{- fail (printf "kodex-app: preseal.directive.boundReleaseSlot must be 'source' or 'target', got %q" $slotChoice) -}}
      {{- end -}}
      {{- if eq $slotChoice "source" -}}
        {{- if or (not $hasSource) (not $hasTarget) -}}
          {{- fail "kodex-app: preseal.directive cutover-authorize with boundReleaseSlot='source' requires both releases.source (e.g. 0.24.0) and releases.target" -}}
        {{- end -}}
        {{- $boundRel = .Values.releases.source -}}
      {{- else -}}
        {{- if not $hasTarget -}}
          {{- fail "kodex-app: preseal.directive mode=cutover-authorize requires releases.target" -}}
        {{- end -}}
        {{- if and $hasSource (eq .Values.releases.source.version "0.24.0") -}}
          {{- fail "kodex-app: preseal.directive mode=cutover-authorize must use boundReleaseSlot='source' while 0.24.0 remains in releases.source" -}}
        {{- end -}}
        {{- if not (kindIs "invalid" $d.targetRoles) -}}
          {{- fail "kodex-app: preseal.directive.targetRoles is permitted only when boundReleaseSlot='source' (dual-slot .0 -> .1 transition)" -}}
        {{- end -}}
        {{- $boundRel = .Values.releases.target -}}
      {{- end -}}
    {{- end -}}
    {{- if ne $boundRel.runtime "jvm" -}}
      {{- fail (printf "kodex-app: preseal.directive mode=%s requires a runtime='jvm' release with digest-pinned images" $d.mode) -}}
    {{- end -}}
    {{- if not (hasKey $d.roles "api") -}}
      {{- fail (printf "kodex-app: preseal.directive mode=%s must bind role 'api' in roles map" $d.mode) -}}
    {{- end -}}
    {{- if and (eq $d.mode "cutover-authorize") (not (hasKey $d.roles "worker")) -}}
      {{- fail "kodex-app: preseal.directive mode=cutover-authorize must bind role 'worker' in roles map" -}}
    {{- end -}}
    {{- if and .Values.admin.enabled (not (hasKey $d.roles "admin")) -}}
      {{- fail (printf "kodex-app: preseal.directive mode=%s must bind role 'admin' when admin.enabled=true" $d.mode) -}}
    {{- end -}}
    {{- include "kodex-app.validatePresealRoleBindings" (dict "label" "preseal.directive.roles" "roles" $d.roles "release" $boundRel "expectedAction" $expectedAction) -}}
    {{- if eq $d.mode "revoke" -}}
      {{- /* P1-7: Anchor revoke strictly to the actual approved prior preseal directive.json raw bytes
             (verified by VAP against live oldObject.data['directive.json']), checking raw SHA-256,
             parsed schema/mode/action/generation/operationId/planSha256/roles parity, and canonical byte equality. */ -}}
      {{- $actualPriorBytesSha := sha256sum $d.reversibleFromDirectiveJson -}}
      {{- if ne $d.reversibleFromDirectiveSha256 $actualPriorBytesSha -}}
        {{- fail (printf "kodex-app: preseal.directive.reversibleFromDirectiveSha256 (%s) does not match sha256sum of reversibleFromDirectiveJson (%s)" $d.reversibleFromDirectiveSha256 $actualPriorBytesSha) -}}
      {{- end -}}
      {{- $priorDoc := $d.reversibleFromDirectiveJson | fromJson -}}
      {{- if or (not (kindIs "map" $priorDoc)) (ne (default "" $priorDoc.schema) "kodex-migration-directive/v1") (ne (default "" $priorDoc.mode) "preseal") (ne (default "" $priorDoc.action) "seal-admission") -}}
        {{- fail "kodex-app: preseal.directive.reversibleFromDirectiveJson must parse to a valid kodex-migration-directive/v1 mode=preseal action=seal-admission JSON object" -}}
      {{- end -}}
      {{- if or (kindIs "invalid" $priorDoc.generation) (ne (int $priorDoc.generation) (int $d.reversibleFromGeneration)) (le (int $d.generation) (int $priorDoc.generation)) -}}
        {{- fail (printf "kodex-app: preseal.directive revoke generation=%d / reversibleFromGeneration=%d mismatches actual prior directive generation=%v" (int $d.generation) (int $d.reversibleFromGeneration) $priorDoc.generation) -}}
      {{- end -}}
      {{- if or (ne (default "" $priorDoc.operationId) $d.operationId) (ne (default "" $priorDoc.planSha256) $d.planSha256) (not (kindIs "invalid" $priorDoc.reversibleFromGeneration)) -}}
        {{- fail "kodex-app: preseal.directive revoke operationId/planSha256 must match actual prior preseal directive.json with reversibleFromGeneration=null" -}}
      {{- end -}}
      {{- if or (not (kindIs "map" $priorDoc.roles)) (ne (len $priorDoc.roles) (len $d.roles)) -}}
        {{- fail "kodex-app: preseal.directive revoke roles set must match actual prior preseal directive.json roles 1-to-1" -}}
      {{- end -}}
      {{- $priorRoles := dict -}}
      {{- range $rName, $rBind := $d.roles -}}
        {{- if not (hasKey $priorDoc.roles $rName) -}}
          {{- fail (printf "kodex-app: preseal.directive revoke role %q is absent from actual prior preseal directive.json" $rName) -}}
        {{- end -}}
        {{- $pBind := index $priorDoc.roles $rName -}}
        {{- if or (not (kindIs "map" $pBind)) (ne (default "" $pBind.action) "seal-admission") (ne (default "" $pBind.version) $rBind.version) (ne (default "" $pBind.imageDigest) $rBind.imageDigest) -}}
          {{- fail (printf "kodex-app: preseal.directive revoke role %q mismatches actual prior preseal directive.json binding" $rName) -}}
        {{- end -}}
        {{- $_ := set $priorRoles $rName (dict "action" "seal-admission" "imageDigest" $pBind.imageDigest "version" $pBind.version) -}}
      {{- end -}}
      {{- $nullVal := $d.targetRoles -}}
      {{- $canonicalPriorJson := (dict
        "action" "seal-admission"
        "generation" (int $priorDoc.generation)
        "mode" "preseal"
        "operationId" $priorDoc.operationId
        "planSha256" $priorDoc.planSha256
        "reversibleFromGeneration" $nullVal
        "roles" $priorRoles
        "schema" "kodex-migration-directive/v1"
      ) | toJson -}}
      {{- if ne $d.reversibleFromDirectiveJson $canonicalPriorJson -}}
        {{- fail "kodex-app: preseal.directive.reversibleFromDirectiveJson is not exact canonical compact JSON matching the approved prior preseal directive shape" -}}
      {{- end -}}
    {{- end -}}
    {{- if and (eq $d.mode "cutover-authorize") (eq $slotChoice "source") -}}
      {{- $tgtRel := .Values.releases.target -}}
      {{- $tgtNeedsPreseal := and (eq $tgtRel.runtime "jvm") (not (kindIs "invalid" $tgtRel.presealMount)) (or $tgtRel.presealMount.api $tgtRel.presealMount.worker (and .Values.admin.enabled $tgtRel.presealMount.admin)) -}}
      {{- if $tgtNeedsPreseal -}}
        {{- if or (kindIs "invalid" $d.targetRoles) (eq (len $d.targetRoles) 0) -}}
          {{- fail "kodex-app: preseal.directive.targetRoles is required during .0 -> .1 transition when releases.target enables presealMount" -}}
        {{- end -}}
        {{- if and $tgtRel.presealMount.api (not (hasKey $d.targetRoles "api")) -}}
          {{- fail "kodex-app: preseal.directive.targetRoles must bind 'api' when releases.target.presealMount.api=true" -}}
        {{- end -}}
        {{- if and $tgtRel.presealMount.worker (not (hasKey $d.targetRoles "worker")) -}}
          {{- fail "kodex-app: preseal.directive.targetRoles must bind 'worker' when releases.target.presealMount.worker=true" -}}
        {{- end -}}
        {{- if and .Values.admin.enabled $tgtRel.presealMount.admin (not (hasKey $d.targetRoles "admin")) -}}
          {{- fail "kodex-app: preseal.directive.targetRoles must bind 'admin' when releases.target.presealMount.admin=true" -}}
        {{- end -}}
      {{- end -}}
      {{- if not (kindIs "invalid" $d.targetRoles) -}}
        {{- if ne $tgtRel.runtime "jvm" -}}
          {{- fail "kodex-app: preseal.directive.targetRoles requires releases.target.runtime='jvm'" -}}
        {{- end -}}
        {{- include "kodex-app.validatePresealRoleBindings" (dict "label" "preseal.directive.targetRoles" "roles" $d.targetRoles "release" $tgtRel "expectedAction" "authorize-start") -}}
      {{- end -}}
    {{- end -}}
  {{- else -}}
    {{- fail (printf "kodex-app: unsupported preseal.directive.mode %q" $d.mode) -}}
  {{- end -}}
{{- end -}}

{{- if .Values.api.smtp.enabled -}}
  {{- if or (kindIs "invalid" .Values.api.smtp.secretName) (empty .Values.api.smtp.secretName) -}}
    {{- fail "kodex-app: api.smtp.secretName is required when api.smtp.enabled=true" -}}
  {{- end -}}
  {{- if or (empty .Values.api.smtp.secretKey) (contains "/" .Values.api.smtp.secretKey) (contains ".." .Values.api.smtp.secretKey) -}}
    {{- fail "kodex-app: api.smtp.secretKey must be a single file name without path separators" -}}
  {{- end -}}
{{- end -}}

{{- if eq $phase "dual-route" -}}
  {{- if or (kindIs "invalid" .Values.l7.bridgeDeadlineEpoch) (lt (int64 .Values.l7.bridgeDeadlineEpoch) (int64 1000000000)) -}}
    {{- fail "kodex-app: operation.phase=dual-route requires l7.bridgeDeadlineEpoch >= 1000000000 (fixed UTC+600s epoch)" -}}
  {{- end -}}
{{- else -}}
  {{- if not (kindIs "invalid" .Values.l7.bridgeDeadlineEpoch) -}}
    {{- fail (printf "kodex-app: l7.bridgeDeadlineEpoch must be null outside operation.phase=dual-route (phase=%s)" $phase) -}}
  {{- end -}}
{{- end -}}

{{- $hasAdoptFrozenL7 := not (kindIs "invalid" .Values.l7.adoptFrozenCaddyfile) -}}
{{- if ne $phase "adopt" -}}
  {{- if not .Values.l7.watchEnabled -}}
    {{- fail (printf "kodex-app: l7.watchEnabled=false is permitted only in operation.phase=adopt (phase=%s)" $phase) -}}
  {{- end -}}
  {{- if .Values.l7.omitServiceAccountName -}}
    {{- fail (printf "kodex-app: l7.omitServiceAccountName=true is permitted only in operation.phase=adopt (phase=%s)" $phase) -}}
  {{- end -}}
  {{- if $hasAdoptFrozenL7 -}}
    {{- fail (printf "kodex-app: l7.adoptFrozenCaddyfile is permitted only in operation.phase=adopt (phase=%s)" $phase) -}}
  {{- end -}}
{{- else if $hasAdoptFrozenL7 -}}
  {{- if not (include "kodex-app.l7Enabled" .) -}}
    {{- fail "kodex-app: l7.adoptFrozenCaddyfile requires L7 enabled (ingress.mode=l7)" -}}
  {{- end -}}
  {{- $actualL7Sha := sha256sum .Values.l7.adoptFrozenCaddyfile.content -}}
  {{- if ne $actualL7Sha .Values.l7.adoptFrozenCaddyfile.sha256 -}}
    {{- fail (printf "kodex-app: l7.adoptFrozenCaddyfile content SHA-256 mismatch (expected %s, computed %s)" .Values.l7.adoptFrozenCaddyfile.sha256 $actualL7Sha) -}}
  {{- end -}}
  {{- if regexMatch "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----|-----BEGIN SSH SIGNATURE-----|\\b(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}\\b|\\bgithub_pat_[A-Za-z0-9_]{20,}\\b|\\bAKIA[0-9A-Z]{16}\\b" .Values.l7.adoptFrozenCaddyfile.content -}}
    {{- fail "kodex-app: forbidden secret or key material detected in l7.adoptFrozenCaddyfile.content" -}}
  {{- end -}}
{{- end -}}

{{- if include "kodex-app.l7Enabled" . -}}
  {{- $_ := include "kodex-app.l7ImageRef" . -}}
  {{- if eq (add (int .Values.l7.strategy.maxSurge) (int .Values.l7.strategy.maxUnavailable)) 0 -}}
    {{- fail "kodex-app: l7.strategy requires maxSurge + maxUnavailable > 0" -}}
  {{- end -}}
  {{- if kindIs "invalid" .Values.l7.edges.ecs.cidr -}}
    {{- fail "kodex-app: l7.edges.ecs.cidr is required when L7 is enabled" -}}
  {{- end -}}
  {{- if not $hasAdoptFrozenL7 -}}
    {{- if or (kindIs "invalid" .Values.l7.defaultSni) (empty .Values.l7.defaultSni) -}}
      {{- fail "kodex-app: l7.defaultSni is required when L7 is enabled without adoptFrozenCaddyfile" -}}
    {{- end -}}
    {{- if or (kindIs "invalid" .Values.l7.probeHost) (empty .Values.l7.probeHost) -}}
      {{- fail "kodex-app: l7.probeHost is required when L7 is enabled without adoptFrozenCaddyfile" -}}
    {{- end -}}
    {{- if or (kindIs "invalid" .Values.l7.edges.ecs.publicHost) (empty .Values.l7.edges.ecs.publicHost) -}}
      {{- fail "kodex-app: l7.edges.ecs.publicHost is required when L7 is enabled without adoptFrozenCaddyfile" -}}
    {{- end -}}
  {{- end -}}
{{- end -}}
{{- end -}}
