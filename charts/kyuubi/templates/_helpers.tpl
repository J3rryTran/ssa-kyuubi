{{/*
  Licensed to the Apache Software Foundation (ASF) under one or more
  contributor license agreements.  See the NOTICE file distributed with
  this work for additional information regarding copyright ownership.
  The ASF licenses this file to You under the Apache License, Version 2.0
  (the "License"); you may not use this file except in compliance with
  the License.  You may obtain a copy of the License at

     http://www.apache.org/licenses/LICENSE-2.0

  Unless required by applicable law or agreed to in writing, software
  distributed under the License is distributed on an "AS IS" BASIS,
  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  See the License for the specific language governing permissions and
  limitations under the License.
*/}}

{{/*
A comma separated string of enabled frontend protocols, e.g. "REST,THRIFT_BINARY".
For details, see 'kyuubi.frontend.protocols': https://kyuubi.readthedocs.io/en/master/configuration/settings.html#frontend
*/}}
{{- define "kyuubi.frontend.protocols" -}}
  {{- $protocols := list }}
  {{- range $name, $frontend := .Values.server }}
    {{- if $frontend.enabled }}
      {{- $protocols = $name | snakecase | upper | append $protocols }}
    {{- end }}
  {{- end }}
  {{- if not $protocols }}
    {{ fail "At least one frontend protocol must be enabled!" }}
  {{- end }}
  {{- $protocols |  join "," }}
{{- end }}

{{/*
Selector labels
*/}}
{{- define "kyuubi.selectorLabels" -}}
app.kubernetes.io/name: {{ .Chart.Name }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{/*
Common labels
*/}}
{{- define "kyuubi.labels" -}}
helm.sh/chart: {{ .Chart.Name }}-{{ .Chart.Version }}
{{ include "kyuubi.selectorLabels" . }}
app.kubernetes.io/version: {{ .Values.image.tag | default .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}

{{/* Helm wiring only: reuse the built-in JDBC provider and existing network policy. */}}
{{- define "kyuubi.jdbcAuthentication.validate" -}}
{{- $jdbc := .Values.jdbcAuthentication | default dict -}}
{{- if $jdbc.enabled -}}
  {{- if not (kindIs "bool" $jdbc.enabled) -}}{{- fail "jdbcAuthentication.enabled must be a boolean" -}}{{- end -}}
  {{- $url := required "jdbcAuthentication.url is required" $jdbc.url -}}
  {{- if or (not (regexMatch "^jdbc:postgresql://[^/@?[:space:]]+/[A-Za-z0-9_]+([?][^[:space:]#]*)?$" $url)) (regexMatch "(?i)(password|user|sslpassword)=" $url) -}}
    {{- fail "JDBC URL must be PostgreSQL without embedded credentials" -}}
  {{- end -}}
  {{- $secret := $jdbc.passwordSecret | default dict -}}
  {{- $secretName := required "jdbcAuthentication.passwordSecret.name is required" $secret.name -}}
  {{- $secretKey := required "jdbcAuthentication.passwordSecret.key is required" $secret.key -}}
  {{- if or (not (regexMatch "^[a-z0-9]([-a-z0-9.]*[a-z0-9])?$" $secretName)) (not (regexMatch "^[A-Za-z0-9_.-]+$" $secretKey)) -}}
    {{- fail "Invalid JDBC password Secret name/key" -}}
  {{- end -}}
  {{- if not (kindIs "slice" $jdbc.proxyHosts) -}}
    {{- fail "jdbcAuthentication.proxyHosts requires a nonempty list: [\"*\"] or IPv4 CIDRs" -}}
  {{- end -}}
  {{- if not $jdbc.proxyHosts -}}{{- fail "Set jdbcAuthentication.proxyHosts explicitly" -}}{{- end -}}
  {{- if has "*" $jdbc.proxyHosts -}}
    {{- if ne (len $jdbc.proxyHosts) 1 -}}{{- fail "Wildcard proxyHosts must be the only entry" -}}{{- end -}}
  {{- else -}}
    {{- range $jdbc.proxyHosts -}}
      {{- if not (regexMatch "^([0-9]{1,3}\\.){3}[0-9]{1,3}/([1-9]|[12][0-9]|3[0-2])$" .) -}}
        {{- fail "JDBC proxyHosts requires [\"*\"] or explicit IPv4 CIDRs without /0" -}}
      {{- end -}}
      {{- range (splitList "." (first (splitList "/" .))) -}}
        {{- if gt (atoi .) 255 -}}{{- fail "Invalid IPv4 address in JDBC proxyHosts" -}}{{- end -}}
      {{- end -}}
    {{- end -}}
  {{- end -}}
  {{- $isolation := .Values.ldapDemo | default dict -}}
  {{- if not $isolation.enabled -}}{{- fail "Keep ldapDemo.enabled for the existing Notebook-only NetworkPolicy" -}}{{- end -}}
  {{- $conf := .Values.kyuubiConf | default dict -}}
  {{- $public := printf "%s\n%s\n%s" ($conf.kyuubiDefaults | default "") ($conf.extraDefaults | default "") ($conf.kyuubiEnv | default "") -}}
  {{- if contains "kyuubi.authentication.jdbc.password" $public -}}{{- fail "JDBC password belongs in passwordSecret, not public config" -}}{{- end -}}
  {{- if contains "kyuubi.authentication.custom.bearer.class" $public -}}{{- fail "Remove bearer provider overrides before the JDBC-only pilot" -}}{{- end -}}
  {{- $overrides := printf "%s\n%s" (toYaml .Values.args) (toYaml .Values.env) -}}
  {{- if or (contains "kyuubi.authentication" $overrides) (contains "KYUUBI_CONF_DIR" ($conf.kyuubiEnv | default "")) -}}
    {{- fail "Do not override JDBC auth via args/env or reset KYUUBI_CONF_DIR in kyuubiEnv" -}}
  {{- end -}}
  {{- $managed := .Values.managedCompute | default dict -}}
  {{- if and $managed.enabled (not (has "kyuubi-sa" ($managed.trustedRunnerUsers | default (list)))) -}}
    {{- fail "Managed workloads need a separate trusted-runner gate for kyuubi-sa; disable for the interactive pilot" -}}
  {{- end -}}
{{- end -}}
{{- end -}}

{{- define "kyuubi.jdbcAuthentication.query" -}}
{{- regexReplaceAll "(?m)^--[^\n]*(\n|$)" (.Files.Get "files/jdbc-authentication-query.sql") "" | splitList "\n" | compact | join " " | trim -}}
{{- end -}}
