{{/*
Internal template helpers for kodex-infra.
Contract rules (H2.1-H2.4):
- No `lookup` calls and no `tpl` evaluation on external/rule files.
- Whitelisted source files under files/ are staged by the packager from:
  Base (always required):
    deploy/otel/otel-collector-config.yaml                    -> files/otel/otel-collector-config.yaml
    deploy/otel/prometheus.yml                                -> files/otel/prometheus.yml
    deploy/otel/alerts/kodex-alerts.yml                       -> files/otel/alerts/kodex-alerts.yml
    deploy/otel/tempo.yaml                                    -> files/otel/tempo.yaml
    deploy/otel/scripts/probe-kodex.py                        -> files/otel/scripts/probe-kodex.py
    deploy/otel/grafana/provisioning/alerting/kodex.yaml      -> files/otel/grafana/provisioning/alerting/kodex.yaml
    deploy/otel/grafana/provisioning/dashboards/kodex.yaml    -> files/otel/grafana/provisioning/dashboards/kodex.yaml
    deploy/otel/grafana/provisioning/datasources/prometheus.yaml -> files/otel/grafana/provisioning/datasources/prometheus.yaml
    deploy/otel/grafana/provisioning/datasources/tempo.yaml   -> files/otel/grafana/provisioning/datasources/tempo.yaml
    deploy/otel/grafana/dashboards/kodex-phase1.json          -> files/otel/grafana/dashboards/kodex-phase1.json
  Optional TLS (required only when observability.tls.rulesEnabled=true):
    deploy/otel/k3s-only/kodex-expected-tls.yml               -> files/otel/k3s-only/kodex-expected-tls.yml
    deploy/otel/k3s-only/kodex-tls.yaml                       -> files/otel/k3s-only/kodex-tls.yaml
  Optional Capacity (required only when observability.capacity.rulesEnabled=true):
    deploy/k8s/capacity/kodex-expected-capacity.yml           -> files/k8s/capacity/kodex-expected-capacity.yml
    deploy/k8s/capacity/grafana.yaml                          -> files/k8s/capacity/grafana.yaml
*/}}

{{- define "kodex-infra.validateNamespace" -}}
{{- if not .Release.Namespace -}}
{{- fail "kodex-infra: .Release.Namespace must be explicitly set (for example `-n kodex`)" -}}
{{- end -}}
{{- end -}}

{{- define "kodex-infra.validateWorkloadIdentity" -}}
{{- $name := .name -}}
{{- $mode := .mode -}}
{{- $image := .image -}}
{{- if and (ne $mode "legacy") (ne $mode "hardened") -}}
{{- fail (printf "kodex-infra: %s.serviceAccountMode must be \"legacy\" or \"hardened\", got %q" $name $mode) -}}
{{- end -}}
{{- if regexMatch ":latest(@|$)" $image -}}
{{- fail (printf "kodex-infra: %s.image must not use floating :latest tag (%q)" $name $image) -}}
{{- end -}}
{{- if and (eq $mode "hardened") (not (regexMatch "@sha256:[0-9a-f]{64}$" $image)) -}}
{{- fail (printf "kodex-infra: %s.serviceAccountMode=hardened requires a pinned @sha256:<64-hex> digest image, got %q" $name $image) -}}
{{- end -}}
{{- end -}}

{{- define "kodex-infra.workloadServiceAccount" -}}
{{- if eq .mode "hardened" -}}
serviceAccountName: default
automountServiceAccountToken: false
{{- else if .legacyAutomountFalse -}}
automountServiceAccountToken: false
{{- end -}}
{{- end -}}

{{- define "kodex-infra.resources" -}}
requests:
  cpu: {{ .requests.cpu | quote }}
  memory: {{ .requests.memory | quote }}
limits:
  cpu: {{ .limits.cpu | quote }}
  memory: {{ .limits.memory | quote }}
{{- end -}}

{{- define "kodex-infra.validateStorage" -}}
{{- include "kodex-infra.validateNamespace" . -}}
{{- if not .Values.storage.nodeHostname -}}
{{- fail "kodex-infra: storage.nodeHostname must be non-empty" -}}
{{- end -}}
{{- $seenPaths := dict -}}
{{- range $key := list "postgres" "redis" "prometheus" "tempo" "grafana" -}}
  {{- $vol := index $.Values.storage.volumes $key -}}
  {{- $p := $vol.hostPath -}}
  {{- if or (not (hasPrefix "/" $p)) (eq $p "/") (contains ".." $p) (contains "//" $p) (hasSuffix "/" $p) -}}
  {{- fail (printf "kodex-infra: storage.volumes.%s.hostPath %q must be a clean absolute path" $key $p) -}}
  {{- end -}}
  {{- if hasKey $seenPaths $p -}}
  {{- fail (printf "kodex-infra: duplicate storage hostPath %q across volumes %s and %s" $p (index $seenPaths $p) $key) -}}
  {{- end -}}
  {{- $_ := set $seenPaths $p $key -}}
{{- end -}}
{{- end -}}

{{- define "kodex-infra.validatePostgres" -}}
{{- include "kodex-infra.validateNamespace" . -}}
{{- include "kodex-infra.validateWorkloadIdentity" (dict "name" "postgres" "mode" .Values.postgres.serviceAccountMode "image" .Values.postgres.image) -}}
{{- $db := .Values.postgres.database -}}
{{- if not $db -}}
{{- fail "kodex-infra: postgres.database must be non-empty" -}}
{{- end -}}
{{- $probeDb := .Values.postgres.probeDatabase -}}
{{- if not (kindIs "invalid" $probeDb) -}}
  {{- if ne $probeDb "postgres" -}}
  {{- fail (printf "kodex-infra: postgres.probeDatabase must be null or \"postgres\", got %q" $probeDb) -}}
  {{- end -}}
  {{- if eq (lower $db) "postgres" -}}
  {{- fail "kodex-infra: postgres.probeDatabase=\"postgres\" is forbidden when postgres.database is also \"postgres\"" -}}
  {{- end -}}
{{- end -}}
{{- end -}}

{{- define "kodex-infra.postgresProbeCommand" -}}
{{- if eq (default "" .Values.postgres.probeDatabase) "postgres" -}}
pg_isready -U "$POSTGRES_USER" -d postgres -h 127.0.0.1 -p 5432
{{- else -}}
pg_isready -U "$POSTGRES_USER" -d "$POSTGRES_DB" -h 127.0.0.1 -p 5432
{{- end -}}
{{- end -}}

{{- define "kodex-infra.validateRedis" -}}
{{- include "kodex-infra.validateNamespace" . -}}
{{- include "kodex-infra.validateWorkloadIdentity" (dict "name" "redis" "mode" .Values.redis.serviceAccountMode "image" .Values.redis.image) -}}
{{- if not (kindIs "invalid" .Values.redis.config.aofUseRdbPreamble) -}}
  {{- if and (ne .Values.redis.config.aofUseRdbPreamble "yes") (ne .Values.redis.config.aofUseRdbPreamble "no") -}}
  {{- fail (printf "kodex-infra: redis.config.aofUseRdbPreamble must be null, \"yes\", or \"no\", got %q" .Values.redis.config.aofUseRdbPreamble) -}}
  {{- end -}}
{{- end -}}
{{- range $rule := .Values.redis.config.save -}}
  {{- if not (regexMatch "^[1-9][0-9]* [1-9][0-9]*$" $rule) -}}
  {{- fail (printf "kodex-infra: invalid redis.config.save rule %q (expected \"<seconds> <changes>\")" $rule) -}}
  {{- end -}}
{{- end -}}
{{- end -}}

{{- define "kodex-infra.validateObservability" -}}
{{- include "kodex-infra.validateNamespace" . -}}
{{- if and .Values.observability.probe.redis.enabled (not .Values.redis.probeAcl.enabled) -}}
{{- fail "kodex-infra: observability.probe.redis.enabled requires redis.probeAcl.enabled (Gate A must precede Gate B)" -}}
{{- end -}}
{{- if and .Values.observability.capacity.probeSamplerEnabled (not .Values.observability.capacity.rulesEnabled) -}}
{{- fail "kodex-infra: observability.capacity.probeSamplerEnabled requires observability.capacity.rulesEnabled (rules must precede collectors)" -}}
{{- end -}}
{{- if .Values.observability.probe.privateCa.enabled -}}
  {{- $caCm := default "" .Values.observability.probe.privateCa.configMapName -}}
  {{- $caKey := default "" .Values.observability.probe.privateCa.key -}}
  {{- if eq $caCm "" -}}
  {{- fail "kodex-infra: observability.probe.privateCa.configMapName is required when privateCa.enabled=true" -}}
  {{- end -}}
  {{- if or (eq $caKey "") (contains "/" $caKey) (contains ".." $caKey) -}}
  {{- fail "kodex-infra: observability.probe.privateCa.key must be a safe ConfigMap key when privateCa.enabled=true" -}}
  {{- end -}}
{{- end -}}
{{- end -}}

{{- define "kodex-infra.requireWhitelistedFile" -}}
{{- $root := index . 0 -}}
{{- $relPath := index . 1 -}}
{{- $content := $root.Files.Get $relPath -}}
{{- if eq (len $content) 0 -}}
{{- fail (printf "kodex-infra: required whitelisted file %q is missing or empty; stage verified deploy/otel and optional deploy/k8s/capacity files into files/ before rendering or packaging" $relPath) -}}
{{- end -}}
{{- $content -}}
{{- end -}}
