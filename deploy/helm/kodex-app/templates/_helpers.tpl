{{- /*
Thin native template helpers for kodex-app (TO42 U2).
- Uses .Release.Namespace everywhere; no lookup, no tpl, no phase table or release slot derivation.
- Each role expresses its own pinned @sha256 image, version, replicas, JVM config, Redis roots, and optional gate.
*/ -}}

{{- define "kodex-app.bridgeGuardEnabled" -}}
{{- if or .Values.bridge.enabled .Values.bridge.guardEnabled -}}
true
{{- end -}}
{{- end -}}

{{- define "kodex-app.requirePinnedImage" -}}
{{- $img := default "" .image -}}
{{- if or (eq $img "") (regexMatch ":latest(@|$)" $img) (not (regexMatch "@sha256:[0-9a-f]{64}$" $img)) -}}
{{- fail (printf "kodex-app: %s.image must be a non-latest pinned @sha256:<64-hex> digest, got %q" .name $img) -}}
{{- end -}}
{{- $img -}}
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

{{- define "kodex-app.turnKeysEnv" -}}
{{- $root := .root -}}
{{- $tk := .turnKeys -}}
{{- $includeEnvTerminal := .includeEnvTerminal -}}
{{- $includeAdmFromCm := default false .includeAdmFromCm -}}
{{- if kindIs "invalid" $tk }}
- name: KODEX_TURN_KEY_PREFIX
  valueFrom:
    configMapKeyRef:
      name: {{ $root.Values.runtimeConfigMap }}
      key: KODEX_TURN_KEY_PREFIX
{{- if $includeAdmFromCm }}
- name: KODEX_COMMAND_ADMISSION_NAMESPACE
  valueFrom:
    configMapKeyRef:
      name: {{ $root.Values.runtimeConfigMap }}
      key: KODEX_COMMAND_ADMISSION_NAMESPACE
      optional: true
{{- end }}
{{- else }}
- name: KODEX_TURN_KEY_PREFIX
  value: {{ $tk.turnKeyPrefix | quote }}
{{- if not (kindIs "invalid" $tk.turnAdmissionKeyPrefix) }}
- name: KODEX_TURN_ADMISSION_KEY_PREFIX
  value: {{ $tk.turnAdmissionKeyPrefix | quote }}
{{- end }}
{{- if and $includeEnvTerminal (not (kindIs "invalid" $tk.envTerminalKeyPrefix)) }}
- name: KODEX_ENV_TERMINAL_KEY_PREFIX
  value: {{ $tk.envTerminalKeyPrefix | quote }}
{{- end }}
{{- if not (kindIs "invalid" $tk.commandAdmissionNamespace) }}
- name: KODEX_COMMAND_ADMISSION_NAMESPACE
  value: {{ $tk.commandAdmissionNamespace | quote }}
{{- end }}
{{- if not (kindIs "invalid" $tk.expectedTurnAdmissionKeyPrefix) }}
- name: KODEX_EXPECTED_TURN_ADMISSION_KEY_PREFIX
  value: {{ $tk.expectedTurnAdmissionKeyPrefix | quote }}
{{- end }}
{{- if and $includeEnvTerminal (not (kindIs "invalid" $tk.expectedEnvTerminalKeyPrefix)) }}
- name: KODEX_EXPECTED_ENV_TERMINAL_KEY_PREFIX
  value: {{ $tk.expectedEnvTerminalKeyPrefix | quote }}
{{- end }}
{{- if not (kindIs "invalid" $tk.expectedCommandAdmissionNamespace) }}
- name: KODEX_EXPECTED_COMMAND_ADMISSION_NAMESPACE
  value: {{ $tk.expectedCommandAdmissionNamespace | quote }}
{{- end }}
{{- end }}
{{- end -}}

{{- define "kodex-app.gateEnv" -}}
{{- $g := . -}}
{{- if not (kindIs "invalid" $g) }}
{{- if eq $g.mode "preseal" }}
- name: KODEX_PRESEAL_FILE
  value: /run/kodex/migration-directive/directive.json
- name: KODEX_PRESEAL_STATE_FILE
  value: /var/lib/kodex-migration/state.json
- name: KODEX_PRESEAL_STATUS_FILE
  value: /var/lib/kodex-migration/status.json
- name: KODEX_PRESEAL_IMAGE_DIGEST
  value: {{ $g.imageDigest | quote }}
- name: KODEX_PRESEAL_BOOTSTRAP_FILE
  value: /var/lib/kodex-migration/bootstrap.json
{{- else if eq $g.mode "target" }}
- name: KODEX_MIGRATION_DIRECTIVE_DIR
  value: /run/kodex/migration-directive
- name: KODEX_MIGRATION_STATE_FILE
  value: /var/lib/kodex-migration/state.json
- name: KODEX_MIGRATION_OPERATION_ID
  value: {{ $g.operationId | quote }}
- name: KODEX_MIGRATION_PLAN_SHA256
  value: {{ $g.planSha256 | quote }}
- name: KODEX_MIGRATION_MIN_GENERATION
  value: {{ int $g.minGeneration | toString | quote }}
- name: KODEX_MIGRATION_BOOTSTRAP_FILE
  value: /var/lib/kodex-migration/bootstrap.json
- name: KODEX_EXPECTED_ARTIFACT_DIGEST
  value: {{ $g.expectedArtifactDigest | quote }}
{{- else }}
{{- fail (printf "kodex-app: unsupported gate.mode %q" $g.mode) }}
{{- end }}
{{- end }}
{{- end -}}

{{- define "kodex-app.gateInitContainers" -}}
{{- $g := .gate -}}
{{- if and (not (kindIs "invalid" $g)) (not (kindIs "invalid" $g.bootstrapKey)) }}
initContainers:
  - name: seed-migration-bootstrap
    image: {{ .image | quote }}
    imagePullPolicy: {{ .pullPolicy }}
    command:
      - cp
      - -L
      - /run/kodex/migration-bootstrap/bootstrap.json
      - /var/lib/kodex-migration/bootstrap.json
    resources:
      requests:
        cpu: "10m"
        memory: "16Mi"
      limits:
        cpu: "100m"
        memory: "32Mi"
    securityContext:
      allowPrivilegeEscalation: false
      readOnlyRootFilesystem: true
      capabilities:
        drop:
          - ALL
    volumeMounts:
      - name: migration-bootstrap
        mountPath: /run/kodex/migration-bootstrap
        readOnly: true
      - name: migration-state
        mountPath: /var/lib/kodex-migration
{{- end }}
{{- end -}}

{{- define "kodex-app.gateVolumeMounts" -}}
{{- if not (kindIs "invalid" .) }}
- name: migration-directive
  mountPath: /run/kodex/migration-directive
  readOnly: true
- name: migration-state
  mountPath: /var/lib/kodex-migration
{{- end }}
{{- end -}}

{{- define "kodex-app.gateVolumes" -}}
{{- $root := .root -}}
{{- $g := .gate -}}
{{- if not (kindIs "invalid" $g) }}
- name: migration-directive
  configMap:
    name: {{ $root.Values.preseal.configMapName }}
    defaultMode: 0444
    items:
      - key: {{ $g.directiveKey | quote }}
        path: directive.json
{{- if not (kindIs "invalid" $g.bootstrapKey) }}
- name: migration-bootstrap
  configMap:
    name: {{ $root.Values.preseal.configMapName }}
    defaultMode: 0444
    items:
      - key: {{ $g.bootstrapKey | quote }}
        path: bootstrap.json
{{- end }}
- name: migration-state
  emptyDir:
    sizeLimit: {{ default $root.Values.preseal.stateVolumeSizeLimit $g.stateVolumeSizeLimit }}
{{- end }}
{{- end -}}

{{- define "kodex-app.postgresHost" -}}{{ default (printf "postgres.%s.svc.cluster.local" .Release.Namespace) .Values.postgres.host }}{{- end -}}
{{- define "kodex-app.redisUri" -}}{{ default (printf "redis://redis.%s.svc.cluster.local:6379" .Release.Namespace) .Values.redis.uri }}{{- end -}}

{{- /* Shared API / Bridge PodSpec renderer. Bridge supplies its own image/port/resources/jvm/turnKeys/gate. */ -}}
{{- define "kodex-app.apiLikePodSpec" -}}
{{- $root := .root -}}
{{- $spec := .spec -}}
{{- $img := include "kodex-app.requirePinnedImage" (dict "name" .roleName "image" $spec.image) -}}
{{- $jvm := default $root.Values.jvmDefaults.api $spec.jvm -}}
{{- $smtp := default $root.Values.api.smtp $spec.smtp -}}
{{- $res := default $root.Values.api.resources $spec.resources -}}
{{- $webPush := $root.Values.webPush.enabled -}}
{{- if and (hasKey $spec "webPushEnabled") (not (kindIs "invalid" $spec.webPushEnabled)) -}}
{{- $webPush = $spec.webPushEnabled -}}
{{- end -}}
serviceAccountName: default
automountServiceAccountToken: false
terminationGracePeriodSeconds: {{ int $spec.terminationGracePeriodSeconds }}
securityContext:
  runAsNonRoot: true
  runAsUser: 10001
  runAsGroup: 10001
  fsGroup: 10001
{{- with (include "kodex-app.gateInitContainers" (dict "gate" $spec.gate "image" $img "pullPolicy" $spec.imagePullPolicy)) }}
{{ . }}
{{- end }}
containers:
  - name: kodex-api
    image: {{ $img | quote }}
    imagePullPolicy: {{ $spec.imagePullPolicy }}
    args:
{{- include "kodex-app.jvmCloudArgs" $jvm | nindent 6 }}
      - serve
      - --role
      - api
      - --host
      - 0.0.0.0
      - --port
      - {{ $spec.port | toString | quote }}
      - --tls-cert
      - /run/secrets/tls/tls.crt
      - --tls-key
      - /run/secrets/tls/tls.key
      - --pg-host
      - {{ include "kodex-app.postgresHost" $root }}
      - --pg-port
      - {{ $root.Values.postgres.port | toString | quote }}
      - --pg-database
      - {{ $root.Values.postgres.database }}
      - --pg-user
      - {{ $root.Values.postgres.appUser }}
      - --pg-ro-user
      - {{ $root.Values.postgres.roUser }}
      - --pg-pool-max-size
      - {{ $spec.pgPoolMaxSize | toString | quote }}
      - --pg-ro-pool-max-size
      - {{ $spec.pgRoPoolMaxSize | toString | quote }}
      - --redis-uri
      - {{ include "kodex-app.redisUri" $root }}
    ports:
      - name: https
        containerPort: {{ int $spec.port }}
    env:
{{- include "kodex-app.turnKeysEnv" (dict "root" $root "turnKeys" $spec.turnKeys "includeEnvTerminal" true) | nindent 6 }}
{{- with (include "kodex-app.gateEnv" $spec.gate) }}
{{- . | nindent 6 }}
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
{{- if $webPush }}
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
{{- if $smtp.enabled }}
      - name: KODEX_SMTP_CONFIG
        value: /opt/kodex/smtp.json
{{- end }}
{{- if gt (int $spec.preStopSleepSeconds) 0 }}
    lifecycle:
      preStop:
        exec:
          command:
            - sh
            - -c
            - {{ printf "sleep %d" (int $spec.preStopSleepSeconds) }}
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
        cpu: {{ $res.requests.cpu | quote }}
        memory: {{ $res.requests.memory | quote }}
      limits:
        cpu: {{ $res.limits.cpu | quote }}
        memory: {{ $res.limits.memory | quote }}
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
{{- if $smtp.enabled }}
      - name: smtp-config
        mountPath: /opt/kodex/smtp.json
        subPath: {{ $smtp.secretKey | quote }}
        readOnly: true
{{- end }}
{{- with (include "kodex-app.gateVolumeMounts" $spec.gate) }}
{{- . | nindent 6 }}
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
{{- if $smtp.enabled }}
  - name: smtp-config
    secret:
      secretName: {{ $smtp.secretName }}
      defaultMode: 0440
      items:
        - key: {{ $smtp.secretKey | quote }}
          path: {{ $smtp.secretKey | quote }}
{{- end }}
{{- with (include "kodex-app.gateVolumes" (dict "root" $root "gate" $spec.gate)) }}
{{- . | nindent 2 }}
{{- end }}
{{- end -}}
