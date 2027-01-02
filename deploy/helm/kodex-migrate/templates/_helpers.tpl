{{- /*
  HU39 R3 helpers for kodex-migrate (§4 L42-45 & §5 L49).
  Renders ONLY one-shot `sql` or `verify` Jobs (non-hook, non-release):
  - Unique Job name derived from OP_ID + activeStepSeq (<= 57 chars).
  - Single-volume immutable material ConfigMap <= 900 KiB (forbids decision.sh).
  - Mandatory Pod schedulingGate on every created Job Pod.
  - Supports long Jobs up to activeDeadlineSeconds <= 86400.
  - Fixed `migrate --verify-only --pg-pool-max-size 2` (no RO pool).
  - Never uses lookup, tpl, Helm hooks, or ttlSecondsAfterFinished.
*/ -}}

{{- define "kodex-migrate.jobName" -}}
{{- if eq .Values.mode "sql" -}}
{{- printf "kodex-migrate-%s-s%d" .Values.operationId (int .Values.activeStepSeq) -}}
{{- else if eq .Values.mode "verify" -}}
{{- printf "kodex-verify-%s-s%d" .Values.operationId (int .Values.activeStepSeq) -}}
{{- else -}}
{{- fail (printf "kodex-migrate: unsupported mode %q" .Values.mode) -}}
{{- end -}}
{{- end -}}

{{- define "kodex-migrate.materialConfigMapName" -}}
{{- $expected := printf "kodex-migrate-mat-%s-s%d" .Values.operationId (int .Values.activeStepSeq) -}}
{{- if and (not (kindIs "invalid" .Values.material)) (not (kindIs "invalid" .Values.material.configMapName)) (not (empty .Values.material.configMapName)) -}}
{{- .Values.material.configMapName -}}
{{- else -}}
{{- $expected -}}
{{- end -}}
{{- end -}}

{{- define "kodex-migrate.imageRef" -}}
{{- $img := .Values.image -}}
{{- if or (kindIs "invalid" $img.repository) (empty $img.repository) -}}
  {{- fail "kodex-migrate: image.repository is required" -}}
{{- end -}}
{{- if or (kindIs "invalid" $img.digest) (not (regexMatch "^sha256:[0-9a-f]{64}$" (toString $img.digest))) -}}
  {{- fail "kodex-migrate: image.digest must be a sha256 digest" -}}
{{- end -}}
{{- if eq .Values.mode "verify" -}}
  {{- if not (contains "/" $img.repository) -}}
    {{- fail (printf "kodex-migrate: verify image repository %q must include a registry prefix" $img.repository) -}}
  {{- end -}}
  {{- if not (hasSuffix "/kodex-cloud-backend" (toString $img.repository)) -}}
    {{- fail (printf "kodex-migrate: verify image repository %q must target /kodex-cloud-backend" $img.repository) -}}
  {{- end -}}
  {{- if not (kindIs "invalid" $img.tag) -}}
    {{- fail "kodex-migrate: verify image must pin by digest with tag=null" -}}
  {{- end -}}
  {{- printf "%s@%s" $img.repository $img.digest -}}
{{- else if eq .Values.mode "sql" -}}
  {{- if not (kindIs "invalid" $img.tag) -}}
    {{- if eq (lower (toString $img.tag)) "latest" -}}
      {{- fail "kodex-migrate: floating :latest tag is forbidden" -}}
    {{- end -}}
    {{- printf "%s:%s@%s" $img.repository $img.tag $img.digest -}}
  {{- else -}}
    {{- printf "%s@%s" $img.repository $img.digest -}}
  {{- end -}}
{{- else -}}
  {{- fail (printf "kodex-migrate: unsupported mode %q" .Values.mode) -}}
{{- end -}}
{{- end -}}

{{- /* Labels stay <= 63 chars; full 64-hex planSha256 is emitted only as a string annotation. */ -}}
{{- define "kodex-migrate.labels" -}}
{{- if eq .Values.mode "sql" }}
app.kubernetes.io/name: kodex-migrate
{{- else if eq .Values.mode "verify" }}
app.kubernetes.io/name: kodex-verify
{{- else }}
{{- fail (printf "kodex-migrate: unsupported mode %q" .Values.mode) }}
{{- end }}
app.kubernetes.io/part-of: kodex
kodex.stream29.github.io/operation-id: {{ .Values.operationId | quote }}
kodex.stream29.github.io/active-step-seq: {{ printf "%d" (int .Values.activeStepSeq) | quote }}
kodex.stream29.github.io/mode: {{ .Values.mode | quote }}
{{- end -}}

{{- define "kodex-migrate.schemaString" -}}
{{- if kindIs "string" . -}}
{{- . -}}
{{- else if or (kindIs "int" .) (kindIs "int64" .) (kindIs "uint64" .) (kindIs "float64" .) -}}
{{- printf "%d" (int64 .) -}}
{{- else -}}
{{- fail (printf "kodex-migrate: unsupported schema wire kind %s" (kindOf .)) -}}
{{- end -}}
{{- end -}}

{{- define "kodex-migrate.validateThreePartVersion" -}}
{{- $field := .field -}}
{{- $raw := .value -}}
{{- if or (kindIs "invalid" $raw) (not (kindIs "string" $raw)) -}}
  {{- fail (printf "kodex-migrate: %s must be a canonical X.Y.Z string" $field) -}}
{{- end -}}
{{- if not (regexMatch "^(0|[1-9][0-9]{0,9})\\.(0|[1-9][0-9]{0,9})\\.(0|[1-9][0-9]{0,9})$" $raw) -}}
  {{- fail (printf "kodex-migrate: %s must match canonical ASCII X.Y.Z without leading zeros or suffix, got %q" $field $raw) -}}
{{- end -}}
{{- range $seg := splitList "." $raw -}}
  {{- $n := int64 $seg -}}
  {{- if or (lt $n (int64 0)) (gt $n (int64 2147483647)) -}}
    {{- fail (printf "kodex-migrate: %s component %q exceeds int32 range 0..2147483647" $field $seg) -}}
  {{- end -}}
{{- end -}}
{{- end -}}

{{- define "kodex-migrate.validateExternalRef" -}}
{{- $field := .field -}}
{{- $raw := .value -}}
{{- $badWords := list "active" "lock" "true" "false" "yes" "no" "on" "off" "1" "0" "none" "null" "nil" "n/a" "na" "todo" "tbd" "default" "placeholder" "example" "test" "dummy" "unknown" "pending" "ok" "approved" "bypass" "skip" -}}
{{- if or (kindIs "invalid" $raw) (not (kindIs "string" $raw)) (not (regexMatch "^[A-Za-z0-9][A-Za-z0-9._:@/+=-]{2,255}$" $raw)) -}}
  {{- fail (printf "kodex-migrate: %s must match ^[A-Za-z0-9][A-Za-z0-9._:@/+=-]{2,255}$, got %v" $field $raw) -}}
{{- end -}}
{{- if has (lower $raw) $badWords -}}
  {{- fail (printf "kodex-migrate: %s %q is a forbidden placeholder word" $field $raw) -}}
{{- end -}}
{{- end -}}

{{- define "kodex-migrate.validateCanonicalSchemaMin0240" -}}
{{- $field := .field -}}
{{- $raw := .value -}}
{{- $_ := include "kodex-migrate.validateThreePartVersion" (dict "field" $field "value" $raw) -}}
{{- $parts := splitList "." $raw -}}
{{- $p0 := int64 (index $parts 0) -}}{{- $p1 := int64 (index $parts 1) -}}{{- $p2 := int64 (index $parts 2) -}}
{{- if or (lt $p0 (int64 0)) (and (eq $p0 (int64 0)) (lt $p1 (int64 24))) -}}
  {{- fail (printf "kodex-migrate: canonical string schema %s %q must be >= '0.24.0' (use integer 33 ONLY for whitelisted PG33)" $field $raw) -}}
{{- end -}}
{{- end -}}

{{- define "kodex-migrate.annotations" -}}
kodex.stream29.github.io/plan-sha256: {{ .Values.planSha256 | quote }}
kodex.stream29.github.io/active-step-seq: {{ printf "%d" (int .Values.activeStepSeq) | quote }}
{{- if eq .Values.mode "sql" }}
kodex.stream29.github.io/bundle-sha256: {{ .Values.material.bundleSha256 | quote }}
kodex.stream29.github.io/driver-sha256: {{ sha256sum (.Files.Get "driver/driver.sh") | quote }}
kodex.stream29.github.io/step-name: {{ .Values.step.name | quote }}
kodex.stream29.github.io/step-direction: {{ .Values.step.direction | quote }}
kodex.stream29.github.io/step-stage: {{ .Values.step.stage | quote }}
kodex.stream29.github.io/script-path: {{ .Values.step.scriptPath | quote }}
{{- if not (kindIs "invalid" .Values.step.edgeSqlPath) }}
kodex.stream29.github.io/edge-sql-path: {{ .Values.step.edgeSqlPath | quote }}
{{- end }}
kodex.stream29.github.io/source-schema: {{ include "kodex-migrate.schemaString" .Values.step.sourceSchema | quote }}
kodex.stream29.github.io/target-schema: {{ include "kodex-migrate.schemaString" .Values.step.targetSchema | quote }}
{{- else if eq .Values.mode "verify" }}
kodex.stream29.github.io/expected-schema: {{ include "kodex-migrate.schemaString" .Values.verify.expectedSchema | quote }}
kodex.stream29.github.io/verify-only: "true"
{{- end }}
{{- end -}}

{{- /* Single-execution Job skeleton header (no ttlSecondsAfterFinished, no retries, no Helm hooks). */ -}}
{{- define "kodex-migrate.jobSpecHeader" -}}
parallelism: 1
completions: 1
backoffLimit: 0
podReplacementPolicy: Failed
activeDeadlineSeconds: {{ int .Values.timeouts.jobActiveDeadlineSeconds }}
{{- end -}}

{{- /* Shared hardened Pod spec security header + mandatory schedulingGate. */ -}}
{{- define "kodex-migrate.podSpecSecurity" -}}
serviceAccountName: default
automountServiceAccountToken: false
restartPolicy: Never
schedulingGates:
  - name: {{ .Values.schedulingGateName | quote }}
securityContext:
  runAsNonRoot: true
{{- if eq .Values.mode "sql" }}
  runAsUser: 999
  runAsGroup: 999
  fsGroup: 999
{{- else if eq .Values.mode "verify" }}
  runAsUser: 10001
  runAsGroup: 10001
  fsGroup: 10001
{{- else }}
{{- fail (printf "kodex-migrate: unsupported mode %q" .Values.mode) }}
{{- end }}
{{- end -}}

{{- define "kodex-migrate.containerSecurityContext" -}}
allowPrivilegeEscalation: false
readOnlyRootFilesystem: true
capabilities:
  drop:
    - ALL
{{- end -}}

{{- define "kodex-migrate.resources" -}}
{{- if eq .Values.mode "sql" -}}
requests:
  cpu: {{ .Values.resources.sql.requests.cpu | quote }}
  memory: {{ .Values.resources.sql.requests.memory | quote }}
limits:
  cpu: {{ .Values.resources.sql.limits.cpu | quote }}
  memory: {{ .Values.resources.sql.limits.memory | quote }}
{{- else if eq .Values.mode "verify" -}}
requests:
  cpu: {{ .Values.resources.verify.requests.cpu | quote }}
  memory: {{ .Values.resources.verify.requests.memory | quote }}
limits:
  cpu: {{ .Values.resources.verify.limits.cpu | quote }}
  memory: {{ .Values.resources.verify.limits.memory | quote }}
{{- else -}}
{{- fail (printf "kodex-migrate: unsupported mode %q" .Values.mode) -}}
{{- end -}}
{{- end -}}

{{- define "kodex-migrate.caVolumeMount" -}}
{{- if .Values.pg.ca.enabled -}}
- name: pg-ca
  mountPath: {{ .Values.pg.ca.mountPath | quote }}
  subPath: {{ .Values.pg.ca.secretKey | quote }}
  readOnly: true
{{- end -}}
{{- end -}}

{{- define "kodex-migrate.caVolume" -}}
{{- if .Values.pg.ca.enabled -}}
- name: pg-ca
  secret:
    secretName: {{ .Values.pg.ca.secretName }}
    defaultMode: 0440
    items:
      - key: {{ .Values.pg.ca.secretKey | quote }}
        path: {{ .Values.pg.ca.secretKey | quote }}
{{- end -}}
{{- end -}}

{{- define "kodex-migrate.validate" -}}
{{- $badOpIds := list "active" "lock" "true" "false" "yes" "no" "on" "off" "1" "0" "none" "null" "nil" "n/a" "na" "todo" "tbd" "default" "placeholder" "example" "test" "dummy" "unknown" "pending" "ok" "approved" "bypass" "skip" -}}
{{- if or (kindIs "invalid" .Values.operationId) (not (regexMatch "^[a-z0-9][a-z0-9-]{1,33}[a-z0-9]$" (toString .Values.operationId))) -}}
  {{- fail (printf "kodex-migrate: operationId %q must match ^[a-z0-9][a-z0-9-]{1,33}[a-z0-9]$" .Values.operationId) -}}
{{- end -}}
{{- if has (lower (toString .Values.operationId)) $badOpIds -}}
  {{- fail (printf "kodex-migrate: operationId %q is a forbidden placeholder or reserved name" .Values.operationId) -}}
{{- end -}}

{{- if kindIs "invalid" .Values.activeStepSeq -}}
  {{- fail "kodex-migrate: activeStepSeq is required (integer 1..9999)" -}}
{{- end -}}
{{- $seq := int64 .Values.activeStepSeq -}}
{{- if or (lt $seq (int64 1)) (gt $seq (int64 9999)) -}}
  {{- fail (printf "kodex-migrate: activeStepSeq must be in 1..9999, got %v" .Values.activeStepSeq) -}}
{{- end -}}

{{- if or (kindIs "invalid" .Values.planSha256) (not (regexMatch "^[0-9a-f]{64}$" (toString .Values.planSha256))) -}}
  {{- fail "kodex-migrate: planSha256 must be a full lowercase 64-hex SHA-256 string" -}}
{{- end -}}

{{- if ne .Values.schedulingGateName "kodex.stream29.github.io/migration-release-gate" -}}
  {{- fail (printf "kodex-migrate: schedulingGateName must be 'kodex.stream29.github.io/migration-release-gate', got %q" .Values.schedulingGateName) -}}
{{- end -}}

{{- if not (has .Values.mode (list "sql" "verify")) -}}
  {{- fail (printf "kodex-migrate: mode must be 'sql' or 'verify', got %q" .Values.mode) -}}
{{- end -}}

{{- $jobName := include "kodex-migrate.jobName" . -}}
{{- if gt (len $jobName) 57 -}}
  {{- fail (printf "kodex-migrate: derived Job name %q exceeds 57 characters (%d)" $jobName (len $jobName)) -}}
{{- end -}}

{{- $_ := include "kodex-migrate.imageRef" . -}}

{{- if or (kindIs "invalid" .Values.pg.ownerRole) (empty .Values.pg.ownerRole) -}}
  {{- fail "kodex-migrate: pg.ownerRole is required" -}}
{{- end -}}
{{- if kindIs "invalid" .Values.pg.appRole -}}
  {{- fail "kodex-migrate: pg.appRole must be a string" -}}
{{- end -}}
{{- if kindIs "invalid" .Values.pg.roRole -}}
  {{- fail "kodex-migrate: pg.roRole must be a string" -}}
{{- end -}}
{{- if or (kindIs "invalid" .Values.pg.database) (empty .Values.pg.database) -}}
  {{- fail "kodex-migrate: pg.database is required" -}}
{{- end -}}
{{- if or (kindIs "invalid" .Values.pg.probeDatabase) (empty .Values.pg.probeDatabase) -}}
  {{- fail "kodex-migrate: pg.probeDatabase is required" -}}
{{- end -}}
{{- if eq .Values.pg.probeDatabase .Values.pg.database -}}
  {{- fail (printf "kodex-migrate: pg.probeDatabase (%q) must differ from business pg.database (%q)" .Values.pg.probeDatabase .Values.pg.database) -}}
{{- end -}}
{{- if or (hasPrefix "pg_" .Values.pg.schema) (eq .Values.pg.schema "information_schema") -}}
  {{- fail (printf "kodex-migrate: pg.schema %q is forbidden" .Values.pg.schema) -}}
{{- end -}}
{{- if or (kindIs "invalid" .Values.pg.credentials.secretName) (empty .Values.pg.credentials.secretName) (kindIs "invalid" .Values.pg.credentials.ownerPasswordKey) (empty .Values.pg.credentials.ownerPasswordKey) -}}
  {{- fail "kodex-migrate: pg.credentials.{secretName,ownerPasswordKey} are required" -}}
{{- end -}}
{{- if and (has .Values.pg.sslMode (list "verify-ca" "verify-full")) (not .Values.pg.ca.enabled) -}}
  {{- fail (printf "kodex-migrate: pg.sslMode=%s requires pg.ca.enabled=true" .Values.pg.sslMode) -}}
{{- end -}}
{{- if and .Values.pg.ca.enabled (eq .Values.pg.sslMode "disable") -}}
  {{- fail "kodex-migrate: pg.ca.enabled=true is incompatible with pg.sslMode=disable" -}}
{{- end -}}
{{- if and .Values.pg.ca.enabled (or (kindIs "invalid" .Values.pg.ca.secretName) (empty .Values.pg.ca.secretName)) -}}
  {{- fail "kodex-migrate: pg.ca.secretName is required when pg.ca.enabled=true" -}}
{{- end -}}

{{- $lock := int .Values.timeouts.lockTimeoutSeconds -}}
{{- $stmt := int .Values.timeouts.statementBudgetSeconds -}}
{{- $sock := int .Values.timeouts.socketTimeoutSeconds -}}
{{- $dead := int .Values.timeouts.jobActiveDeadlineSeconds -}}
{{- if not (and (lt $lock $stmt) (lt $stmt $sock) (lt $sock $dead) (le $dead 86400)) -}}
  {{- fail (printf "kodex-migrate: timeouts must satisfy lock (%d) < statement (%d) < socket (%d) < jobActiveDeadline (%d) <= 86400" $lock $stmt $sock $dead) -}}
{{- end -}}

{{- if eq .Values.mode "sql" -}}
  {{- if not (regexMatch "^[A-Za-z_][A-Za-z0-9_]{0,62}$" .Values.pg.schema) -}}
    {{- fail (printf "kodex-migrate: mode=sql requires unquoted SQL identifier for pg.schema, got %q" .Values.pg.schema) -}}
  {{- end -}}
  {{- if and (not (empty .Values.pg.appRole)) (not (regexMatch "^[A-Za-z_][A-Za-z0-9_]{0,62}$" .Values.pg.appRole)) -}}
    {{- fail (printf "kodex-migrate: mode=sql requires unquoted SQL identifier for pg.appRole, got %q" .Values.pg.appRole) -}}
  {{- end -}}
  {{- if and (not (empty .Values.pg.roRole)) (not (regexMatch "^[A-Za-z_][A-Za-z0-9_]{0,62}$" .Values.pg.roRole)) -}}
    {{- fail (printf "kodex-migrate: mode=sql requires unquoted SQL identifier for pg.roRole, got %q" .Values.pg.roRole) -}}
  {{- end -}}
  {{- if kindIs "invalid" .Values.material -}}
    {{- fail "kodex-migrate: mode=sql requires material block" -}}
  {{- end -}}
  {{- if kindIs "invalid" .Values.step -}}
    {{- fail "kodex-migrate: mode=sql requires step block" -}}
  {{- end -}}
  {{- if not (kindIs "invalid" .Values.verify) -}}
    {{- fail "kodex-migrate: mode=sql requires verify=null" -}}
  {{- end -}}
  {{- $expectedCm := printf "kodex-migrate-mat-%s-s%d" .Values.operationId (int .Values.activeStepSeq) -}}
  {{- if gt (len $expectedCm) 63 -}}
    {{- fail (printf "kodex-migrate: derived material ConfigMap name %q exceeds 63 characters" $expectedCm) -}}
  {{- end -}}
  {{- if and (not (kindIs "invalid" .Values.material.configMapName)) (not (empty .Values.material.configMapName)) (ne .Values.material.configMapName $expectedCm) -}}
    {{- fail (printf "kodex-migrate: material.configMapName %q must equal %q (VAP locked name)" .Values.material.configMapName $expectedCm) -}}
  {{- end -}}
  {{- if or (kindIs "invalid" .Values.material.bundleSha256) (not (regexMatch "^[0-9a-f]{64}$" (toString .Values.material.bundleSha256))) -}}
    {{- fail "kodex-migrate: material.bundleSha256 must be a full lowercase 64-hex SHA-256 string" -}}
  {{- end -}}
  {{- if ne .Values.material.driverPath "/mnt/migration/driver/driver.sh" -}}
    {{- fail (printf "kodex-migrate: material.driverPath must be '/mnt/migration/driver/driver.sh', got %q" .Values.material.driverPath) -}}
  {{- end -}}
  {{- if gt (int .Values.material.maxEncodedBytes) 921600 -}}
    {{- fail "kodex-migrate: material.maxEncodedBytes must not exceed 921600 (900 KiB)" -}}
  {{- end -}}
  {{- if eq (len .Values.material.files) 0 -}}
    {{- fail "kodex-migrate: mode=sql requires non-empty material.files" -}}
  {{- end -}}
  {{- $chartDriverBytes := .Files.Get "driver/driver.sh" -}}
  {{- if eq (len $chartDriverBytes) 0 -}}
    {{- fail "kodex-migrate: chart is missing embedded driver/driver.sh" -}}
  {{- end -}}
  {{- $chartDriverSha := sha256sum $chartDriverBytes -}}
  {{- $seenKeys := dict -}}
  {{- $seenPaths := dict -}}
  {{- $pathToSha := dict -}}
  {{- $forbiddenFiles := list "decision.sh" ".env" ".netrc" ".npmrc" ".git-credentials" "allowed_signers" "kubeconfig" "app.kubeconfig" "infra.kubeconfig" "smtp.json" "smtp-config.json" "shadow" "gshadow" "id_rsa" "id_ed25519" "id_ecdsa" "plan.json" "plan.json.sig" "release.json" "release.json.sig" -}}
  {{- $encodedEstimate := 2048 -}}
  {{- range $idx, $f := .Values.material.files -}}
    {{- $expectedKey := printf "f%04d" (add $idx 1) -}}
    {{- if ne $f.key $expectedKey -}}
      {{- fail (printf "kodex-migrate: material.files[%d].key must be contiguous flat key %q, got %q" $idx $expectedKey $f.key) -}}
    {{- end -}}
    {{- if hasKey $seenKeys $f.key -}}
      {{- fail (printf "kodex-migrate: duplicate material key %q" $f.key) -}}
    {{- end -}}
    {{- $_ := set $seenKeys $f.key true -}}
    {{- if or (hasPrefix "/" $f.path) (contains "\\" $f.path) (regexMatch "(^|/)\\.\\.?(/|$)" $f.path) (not (regexMatch "^(driver|scripts/maintenance|backend/persistence)/[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$" $f.path)) -}}
      {{- fail (printf "kodex-migrate: unsafe or out-of-tree material path %q" $f.path) -}}
    {{- end -}}
    {{- $baseLower := lower (base $f.path) -}}
    {{- if or (has $baseLower $forbiddenFiles) (regexMatch "\\.(pem|key|p12|pfx|jks|keystore|kdbx|sig|kubeconfig|env)$" $baseLower) -}}
      {{- fail (printf "kodex-migrate: forbidden credential, state, or obsolete decision.sh material path %q" $f.path) -}}
    {{- end -}}
    {{- if hasKey $seenPaths $f.path -}}
      {{- fail (printf "kodex-migrate: duplicate material path %q" $f.path) -}}
    {{- end -}}
    {{- $_ := set $seenPaths $f.path true -}}
    {{- if or (kindIs "invalid" $f.sha256) (not (regexMatch "^[0-9a-f]{64}$" (toString $f.sha256))) -}}
      {{- fail (printf "kodex-migrate: material.files[%d].sha256 must be lowercase 64-hex" $idx) -}}
    {{- end -}}
    {{- if or (kindIs "invalid" $f.content) (not (kindIs "string" $f.content)) (eq (len $f.content) 0) -}}
      {{- fail (printf "kodex-migrate: material.files[%d].content (%q) must be a non-empty string" $idx $f.path) -}}
    {{- end -}}
    {{- /* P1-9: verify actual content SHA-256 against declared sha256 for every single material file. */ -}}
    {{- $computedSha := sha256sum $f.content -}}
    {{- if ne $computedSha $f.sha256 -}}
      {{- fail (printf "kodex-migrate: material.files[%d] (%q) content SHA-256 mismatch (declared %s, computed %s)" $idx $f.path $f.sha256 $computedSha) -}}
    {{- end -}}
    {{- /* P1-9: bind driver/driver.sh strictly to the packaged Chart's own driver bytes. */ -}}
    {{- if eq $f.path "driver/driver.sh" -}}
      {{- if or (ne $computedSha $chartDriverSha) (ne $f.content $chartDriverBytes) -}}
        {{- fail (printf "kodex-migrate: material driver/driver.sh must match chart-packaged driver/driver.sh byte-for-byte (chart %s, provided %s)" $chartDriverSha $computedSha) -}}
      {{- end -}}
    {{- end -}}
    {{- $_ := set $pathToSha $f.path $computedSha -}}
    {{- if regexMatch "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----|-----BEGIN SSH SIGNATURE-----|\\b(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}\\b|\\bgithub_pat_[A-Za-z0-9_]{20,}\\b|\\bAKIA[0-9A-Z]{16}\\b|\\bLTAI[0-9A-Za-z]{12,}\\b" $f.content -}}
      {{- fail (printf "kodex-migrate: forbidden secret or signature marker detected inside material file %q" $f.path) -}}
    {{- end -}}
    {{- $encodedEstimate = add $encodedEstimate (add (len $f.key) (add (len (toJson $f.content)) 16)) -}}
  {{- end -}}
  {{- if gt $encodedEstimate (int .Values.material.maxEncodedBytes) -}}
    {{- fail (printf "kodex-migrate: encoded ConfigMap estimate (%d bytes) exceeds maxEncodedBytes (%d)" $encodedEstimate (int .Values.material.maxEncodedBytes)) -}}
  {{- end -}}
  {{- if not (hasKey $seenPaths "driver/driver.sh") -}}
    {{- fail "kodex-migrate: required unidirectional driver 'driver/driver.sh' is missing from material.files" -}}
  {{- end -}}
  {{- /* P1-9: compute canonical sorted manifest digest over all material files and bind to bundleSha256. */ -}}
  {{- $manifestLines := "" -}}
  {{- range $p := (keys $pathToSha | sortAlpha) -}}
    {{- $manifestLines = printf "%s%s  %s\n" $manifestLines (index $pathToSha $p) $p -}}
  {{- end -}}
  {{- $computedBundleSha := sha256sum $manifestLines -}}
  {{- if ne $computedBundleSha .Values.material.bundleSha256 -}}
    {{- fail (printf "kodex-migrate: material.bundleSha256 mismatch (declared %s, computed %s over canonical sorted manifest)" .Values.material.bundleSha256 $computedBundleSha) -}}
  {{- end -}}

  {{- /* Validate unidirectional migration step metadata and script presence. */ -}}
  {{- $st := .Values.step -}}
  {{- if or (kindIs "invalid" $st.name) (not (regexMatch "^[a-z0-9][a-z0-9-]{0,62}$" (toString $st.name))) (has (lower (toString $st.name)) $badOpIds) -}}
    {{- fail (printf "kodex-migrate: step.name %q is invalid or a forbidden placeholder" $st.name) -}}
  {{- end -}}
  {{- $dirStage := printf "%s:%s" $st.direction $st.stage -}}
  {{- if not (has $dirStage (list "forward:expand" "forward:upgrade" "forward:switch" "forward:clean" "forward:contract" "rollback:rollback-expand" "rollback:rollback")) -}}
    {{- fail (printf "kodex-migrate: invalid step direction/stage pair %q" $dirStage) -}}
  {{- end -}}
  {{- $expectedStepDir := printf "scripts/maintenance/%s" $st.name -}}
  {{- $expectedScript := printf "%s/%s.sql" $expectedStepDir $st.stage -}}
  {{- if ne $st.scriptPath $expectedScript -}}
    {{- fail (printf "kodex-migrate: step.scriptPath %q must equal %q" $st.scriptPath $expectedScript) -}}
  {{- end -}}
  {{- if not (hasKey $seenPaths $st.scriptPath) -}}
    {{- fail (printf "kodex-migrate: step.scriptPath %q is missing from material.files" $st.scriptPath) -}}
  {{- end -}}
  {{- if not (hasKey $seenPaths (printf "%s/README.md" $expectedStepDir)) -}}
    {{- fail (printf "kodex-migrate: step manual %q is missing from material.files" (printf "%s/README.md" $expectedStepDir)) -}}
  {{- end -}}

  {{- if has $st.stage (list "upgrade" "rollback" "switch") -}}
    {{- if kindIs "invalid" $st.isolationReceiptRef -}}
      {{- fail (printf "kodex-migrate: step.stage=%s requires step.isolationReceiptRef" $st.stage) -}}
    {{- end -}}
  {{- end -}}
  {{- if not (kindIs "invalid" $st.isolationReceiptRef) -}}
    {{- $_ := include "kodex-migrate.validateExternalRef" (dict "field" "step.isolationReceiptRef" "value" $st.isolationReceiptRef) -}}
    {{- if eq $st.isolationReceiptRef .Values.operationId -}}
      {{- fail "kodex-migrate: step.isolationReceiptRef must differ from operationId" -}}
    {{- end -}}
  {{- end -}}
  {{- if not (kindIs "invalid" $st.redisDrainReceiptRef) -}}
    {{- $_ := include "kodex-migrate.validateExternalRef" (dict "field" "step.redisDrainReceiptRef" "value" $st.redisDrainReceiptRef) -}}
    {{- if eq $st.redisDrainReceiptRef .Values.operationId -}}
      {{- fail "kodex-migrate: step.redisDrainReceiptRef must differ from operationId" -}}
    {{- end -}}
  {{- end -}}

  {{- $hasEdge := not (kindIs "invalid" $st.edgeSqlPath) -}}
  {{- if $hasEdge -}}
    {{- if or (ne $st.edgeSqlPath (printf "%s/edge.sql" $expectedStepDir)) (not (hasKey $seenPaths $st.edgeSqlPath)) -}}
      {{- fail (printf "kodex-migrate: step.edgeSqlPath %q must equal %q and exist in material.files" $st.edgeSqlPath (printf "%s/edge.sql" $expectedStepDir)) -}}
    {{- end -}}
  {{- end -}}

  {{- $src := $st.sourceSchema -}}
  {{- $tgt := $st.targetSchema -}}
  {{- $srcIsStr := kindIs "string" $src -}}
  {{- $tgtIsStr := kindIs "string" $tgt -}}
  {{- $srcIsNum := or (kindIs "int" $src) (kindIs "int64" $src) (kindIs "uint64" $src) (kindIs "float64" $src) -}}
  {{- $tgtIsNum := or (kindIs "int" $tgt) (kindIs "int64" $tgt) (kindIs "uint64" $tgt) (kindIs "float64" $tgt) -}}
  {{- $isBClassV24Edge := false -}}
  {{- if and $srcIsNum $tgtIsStr -}}
    {{- if or (ne (printf "%v" $src) "33") (ne (int64 $src) (int64 33)) (ne $tgt "0.24.0") -}}
      {{- fail (printf "kodex-migrate: legacy structural transition permits ONLY 33 -> '0.24.0', got %v -> %v" $src $tgt) -}}
    {{- end -}}
    {{- if ne $st.name "to-0-24-0" -}}
      {{- fail (printf "kodex-migrate: structural edge 33 -> '0.24.0' requires step.name='to-0-24-0', got %q" $st.name) -}}
    {{- end -}}
    {{- if not $hasEdge -}}
      {{- fail "kodex-migrate: structural edge 33 -> '0.24.0' requires step.edgeSqlPath" -}}
    {{- end -}}
    {{- $isBClassV24Edge = true -}}
  {{- else if and $srcIsNum $tgtIsNum -}}
    {{- /* P2-3: historical 32 -> 33 edge is strictly forbidden; integer pair allows ONLY same-schema 33 -> 33 data maintenance. */ -}}
    {{- if not (and (eq (int64 $src) (int64 33)) (eq (int64 $tgt) (int64 33))) -}}
      {{- fail (printf "kodex-migrate: historical integer schema edges (including 32 -> 33) are forbidden; integer pair permits ONLY same-schema 33 -> 33, got %v -> %v" $src $tgt) -}}
    {{- end -}}
    {{- if hasPrefix "to-" $st.name -}}
      {{- fail (printf "kodex-migrate: same-schema 33 -> 33 step must not use reserved structural prefix 'to-': %q" $st.name) -}}
    {{- end -}}
    {{- if $hasEdge -}}
      {{- fail "kodex-migrate: same-schema 33 -> 33 step must keep step.edgeSqlPath=null" -}}
    {{- end -}}
  {{- else if and $srcIsStr $tgtIsStr -}}
    {{- $_ := include "kodex-migrate.validateCanonicalSchemaMin0240" (dict "field" "step.sourceSchema" "value" $src) -}}
    {{- $_ := include "kodex-migrate.validateCanonicalSchemaMin0240" (dict "field" "step.targetSchema" "value" $tgt) -}}
    {{- $sp := splitList "." $src -}}
    {{- $tp := splitList "." $tgt -}}
    {{- $s0 := int64 (index $sp 0) -}}{{- $s1 := int64 (index $sp 1) -}}{{- $s2 := int64 (index $sp 2) -}}
    {{- $t0 := int64 (index $tp 0) -}}{{- $t1 := int64 (index $tp 1) -}}{{- $t2 := int64 (index $tp 2) -}}
    {{- if or (lt $t0 $s0) (and (eq $t0 $s0) (lt $t1 $s1)) (and (eq $t0 $s0) (eq $t1 $s1) (lt $t2 $s2)) -}}
      {{- fail (printf "kodex-migrate: backward DB schema downgrade is forbidden: %q -> %q" $src $tgt) -}}
    {{- end -}}
    {{- if eq $src $tgt -}}
      {{- if hasPrefix "to-" $st.name -}}
        {{- fail (printf "kodex-migrate: same-schema step must not use reserved structural prefix 'to-': %q" $st.name) -}}
      {{- end -}}
      {{- if $hasEdge -}}
        {{- fail "kodex-migrate: same-schema step must keep step.edgeSqlPath=null" -}}
      {{- end -}}
    {{- else -}}
      {{- $expectedEdgeName := printf "to-%s" (replace "." "-" $tgt) -}}
      {{- if ne $st.name $expectedEdgeName -}}
        {{- fail (printf "kodex-migrate: structural schema edge %q -> %q requires step.name=%q, got %q" $src $tgt $expectedEdgeName $st.name) -}}
      {{- end -}}
      {{- if not $hasEdge -}}
        {{- fail (printf "kodex-migrate: structural schema edge %q -> %q requires step.edgeSqlPath" $src $tgt) -}}
      {{- end -}}
    {{- end -}}
  {{- else -}}
    {{- fail (printf "kodex-migrate: illegal schema pair %v -> %v" $src $tgt) -}}
  {{- end -}}

  {{- /* P2-3 & P2-4: switch/clean belong ONLY to 33 -> 0.24.0, and B-class E/O require all 3 budgets. */ -}}
  {{- if and (has $st.stage (list "switch" "clean")) (not $isBClassV24Edge) -}}
    {{- fail (printf "kodex-migrate: stage=%s is permitted ONLY on the unique B-class structural edge 33 -> '0.24.0'" $st.stage) -}}
  {{- end -}}
  {{- if and $isBClassV24Edge (has $st.stage (list "expand" "clean")) -}}
    {{- if kindIs "invalid" $st.batchBudget -}}
      {{- fail (printf "kodex-migrate: B-class 33 -> 0.24.0 stage=%s requires step.batchBudget with maxBatches, maxDurationSeconds, and maxBytes" $st.stage) -}}
    {{- end -}}
    {{- if or (kindIs "invalid" $st.batchBudget.maxBatches) (kindIs "invalid" $st.batchBudget.maxDurationSeconds) (kindIs "invalid" $st.batchBudget.maxBytes) -}}
      {{- fail (printf "kodex-migrate: B-class 33 -> 0.24.0 stage=%s requires ALL three budgets: maxBatches, maxDurationSeconds, and maxBytes" $st.stage) -}}
    {{- end -}}
    {{- if or (lt (int64 $st.batchBudget.maxBatches) (int64 1)) (lt (int64 $st.batchBudget.maxDurationSeconds) (int64 1)) (lt (int64 $st.batchBudget.maxBytes) (int64 1)) -}}
      {{- fail (printf "kodex-migrate: B-class stage=%s batchBudget fields must all be positive integers" $st.stage) -}}
    {{- end -}}
    {{- if ge (int64 $st.batchBudget.maxDurationSeconds) (int64 $sock) -}}
      {{- fail (printf "kodex-migrate: step.batchBudget.maxDurationSeconds (%d) must be strictly less than timeouts.socketTimeoutSeconds (%d)" (int64 $st.batchBudget.maxDurationSeconds) $sock) -}}
    {{- end -}}
  {{- else if not (kindIs "invalid" $st.batchBudget) -}}
    {{- if and (not (kindIs "invalid" $st.batchBudget.maxDurationSeconds)) (ge (int64 $st.batchBudget.maxDurationSeconds) (int64 $sock)) -}}
      {{- fail (printf "kodex-migrate: step.batchBudget.maxDurationSeconds (%d) must be strictly less than timeouts.socketTimeoutSeconds (%d)" (int64 $st.batchBudget.maxDurationSeconds) $sock) -}}
    {{- end -}}
  {{- end -}}

{{- else if eq .Values.mode "verify" -}}
  {{- if not (has .Values.pg.sslMode (list "disable" "require" "verify-ca" "verify-full")) -}}
    {{- fail (printf "kodex-migrate: mode=verify supports pg.sslMode in [disable, require, verify-ca, verify-full], got %q" .Values.pg.sslMode) -}}
  {{- end -}}
  {{- if not (kindIs "invalid" .Values.material) -}}
    {{- fail "kodex-migrate: mode=verify requires material=null" -}}
  {{- end -}}
  {{- if not (kindIs "invalid" .Values.step) -}}
    {{- fail "kodex-migrate: mode=verify requires step=null" -}}
  {{- end -}}
  {{- if kindIs "invalid" .Values.verify -}}
    {{- fail "kodex-migrate: mode=verify requires verify block" -}}
  {{- end -}}
  {{- if not .Values.verify.verifyOnly -}}
    {{- fail "kodex-migrate: mode=verify requires verify.verifyOnly=true (Exact verify only, rejects empty schema)" -}}
  {{- end -}}
  {{- $es := .Values.verify.expectedSchema -}}
  {{- if kindIs "string" $es -}}
    {{- $_ := include "kodex-migrate.validateCanonicalSchemaMin0240" (dict "field" "verify.expectedSchema" "value" $es) -}}
  {{- else if or (kindIs "int" $es) (kindIs "int64" $es) (kindIs "uint64" $es) (kindIs "float64" $es) -}}
    {{- if or (ne (printf "%v" $es) "33") (ne (int64 $es) (int64 33)) -}}
      {{- fail (printf "kodex-migrate: integer verify.expectedSchema permits ONLY whitelisted legacy 33, got %v" $es) -}}
    {{- end -}}
  {{- else -}}
    {{- fail (printf "kodex-migrate: verify.expectedSchema must be canonical X.Y.Z or whitelisted legacy 33, got %s" (kindOf $es)) -}}
  {{- end -}}
  {{- if eq (len .Values.verify.jvm.gcFlags) 0 -}}
    {{- fail "kodex-migrate: verify.jvm.gcFlags must be non-empty" -}}
  {{- end -}}
  {{- range $flag := .Values.verify.jvm.gcFlags -}}
    {{- if or (hasPrefix "-javaagent" $flag) (hasPrefix "-agentlib" $flag) (hasPrefix "-agentpath" $flag) (hasPrefix "-Xbootclasspath" $flag) (hasPrefix "-XX:OnError" $flag) (hasPrefix "-XX:OnOutOfMemoryError" $flag) -}}
      {{- fail (printf "kodex-migrate: forbidden JVM flag in verify.jvm.gcFlags: %q" $flag) -}}
    {{- end -}}
  {{- end -}}
{{- end -}}
{{- end -}}
