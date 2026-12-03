{{- define "camunda-eval.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "camunda-eval.fullname" -}}
{{- if .Values.fullnameOverride -}}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" -}}
{{- else if contains (include "camunda-eval.name" .) .Release.Name -}}
{{- .Release.Name | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name (include "camunda-eval.name" .) | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}

{{- define "camunda-eval.selectorLabels" -}}
app.kubernetes.io/name: {{ include "camunda-eval.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{- define "camunda-eval.labels" -}}
{{ include "camunda-eval.selectorLabels" . }}
app.kubernetes.io/version: {{ include "camunda-eval.tag" . | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version }}
camunda-eval/tier: {{ .Values.tier | quote }}
{{- end -}}

{{- define "camunda-eval.tag" -}}
{{- default .Chart.AppVersion .Values.image.tag -}}
{{- end -}}

{{- define "camunda-eval.image" -}}
{{- $repo := .Values.image.repository -}}
{{- with .Values.image.registry -}}
{{- $repo = printf "%s/%s" (trimSuffix "/" .) (trimPrefix "/" $repo) -}}
{{- end -}}
{{- printf "%s:%s" $repo (include "camunda-eval.tag" .) -}}
{{- end -}}

{{/* The base path as the app serves it: "" or "/a/b", no trailing slash. */}}
{{- define "camunda-eval.basePath" -}}
{{- $p := trimAll "/" (default "" .Values.basePath) -}}
{{- if $p }}{{ printf "/%s" $p }}{{ end -}}
{{- end -}}

{{/* The applications in the entrypoint's form: name=file,file[@topic], space-separated. */}}
{{- define "camunda-eval.apps" -}}
{{- $specs := list -}}
{{- range .Values.kafka.apps -}}
{{- $spec := printf "%s=%s" .name (join "," .files) -}}
{{- if .topic }}{{ $spec = printf "%s@%s" $spec .topic }}{{ end -}}
{{- $specs = append $specs $spec -}}
{{- end -}}
{{- join " " $specs -}}
{{- end -}}

{{- define "camunda-eval.secretName" -}}
{{- if .Values.secret.existingSecret -}}
{{- .Values.secret.existingSecret -}}
{{- else if .Values.secret.values -}}
{{- printf "%s-env" (include "camunda-eval.fullname" .) -}}
{{- end -}}
{{- end -}}

{{/* Settings that would only fail once the pod starts, or are unsafe, stop the render instead. */}}
{{- define "camunda-eval.validate" -}}
{{- $v := .Values -}}
{{- if not (regexMatch "^[a-z0-9]([a-z0-9-]*[a-z0-9])?$" (default "" $v.tier)) -}}
{{- fail "tier is required, in lower case: the tier this instance serves (dev, stg, prod)" -}}
{{- end -}}
{{- if not (has $v.role (list "author" "deployer")) -}}
{{- fail (printf "role must be author or deployer, not %q" (toString $v.role)) -}}
{{- end -}}
{{- if and (eq $v.tier "prod") (ne $v.role "deployer") -}}
{{- fail "a prod tier must have role deployer: prod deploys release tags and has no authoring" -}}
{{- end -}}
{{- if and (eq $v.role "deployer") (eq (toString $v.allowDraft) "true") -}}
{{- fail "allowDraft needs role author: a deployer deploys release tags only" -}}
{{- end -}}
{{- if and (eq $v.tier "prod") $v.auth.anonymousUser -}}
{{- fail "auth.anonymousUser is for a trial only: on prod, identity comes from the gateway (auth.userHeader)" -}}
{{- end -}}
{{- if and $v.kafka.apps (not $v.kafka.bootstrap) -}}
{{- fail "kafka.bootstrap is required with kafka.apps: this tier's brokers, host:port[,host:port]" -}}
{{- end -}}
{{- if and (not $v.git.remoteUrl) (not $v.persistence.enabled) -}}
{{- fail "persistence must be enabled when git.remoteUrl is blank: the volume is the only copy of the rules" -}}
{{- end -}}
{{- range $v.kafka.apps -}}
{{- if not (regexMatch "^[A-Za-z0-9._-]+$" (default "" .name)) -}}
{{- fail (printf "kafka.apps: every application needs a name of letters, digits, '.', '_' or '-' (got %q)" (toString .name)) -}}
{{- end -}}
{{- if not .files -}}
{{- fail (printf "kafka.apps: %s needs the rule files it reads (files: [...])" .name) -}}
{{- end -}}
{{- range .files -}}
{{- if not (regexMatch "^[A-Za-z0-9._-]+$" (toString .)) -}}
{{- fail (printf "kafka.apps: %q is not a rule file name" (toString .)) -}}
{{- end -}}
{{- end -}}
{{- if and .topic (not (regexMatch "^[A-Za-z0-9._-]{1,249}$" .topic)) -}}
{{- fail (printf "kafka.apps: %q is not a Kafka topic name" .topic) -}}
{{- end -}}
{{- end -}}
{{- if and $v.secret.existingSecret $v.secret.values -}}
{{- fail "secret: set existingSecret or values, not both" -}}
{{- end -}}
{{- range $key, $_ := $v.secret.values -}}
{{- if not (regexMatch "^[A-Za-z_][A-Za-z0-9_]*$" $key) -}}
{{- fail (printf "secret.values: %q is not an environment variable name" $key) -}}
{{- end -}}
{{- end -}}
{{- if and $v.httpRoute.enabled (not $v.httpRoute.parentRefs) -}}
{{- fail "httpRoute.parentRefs is required when httpRoute is enabled: the gateway listener(s) to attach to" -}}
{{- end -}}
{{- if and $v.networkPolicy.enabled (not $v.networkPolicy.from) -}}
{{- fail "networkPolicy.from is required when networkPolicy is enabled (an empty list would let everyone in)" -}}
{{- end -}}
{{- end -}}
