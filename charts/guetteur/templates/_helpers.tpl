{{/* Étiquettes communes : app = le nom du composant, comme dans les manifestes kustomize. */}}
{{- define "guetteur.labels" -}}
app.kubernetes.io/part-of: guetteur
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version }}
{{- end }}

{{/* Les fichiers .cfg de supervision, en données de ConfigMap. */}}
{{- define "guetteur.configuration.donnees" -}}
{{- range $chemin, $_ := .Files.Glob "files/configuration/*.cfg" }}
{{ base $chemin }}: |
{{ $.Files.Get $chemin | indent 2 }}
{{- end }}
{{- end }}

{{/* Le nom du ConfigMap porte un condensé de son contenu : modifier un .cfg redéploie les pods. */}}
{{- define "guetteur.configuration.nom" -}}
{{ .Values.noms.guetteur }}-configuration-{{ include "guetteur.configuration.donnees" . | sha256sum | trunc 10 }}
{{- end }}

{{/* Le Secret des mots de passe : celui qu'on crée, ou celui qui existe déjà. */}}
{{- define "guetteur.secret" -}}
{{ .Values.secrets.nom }}
{{- end }}

{{/*
Image : dépôt:étiquette. L'étiquette doit être une chaîne : un commit dont les 8 caractères sont tous des chiffres (78402587) devient un
nombre en YAML non guillemeté, et Helm l'écrit alors 7.8402587e+07 (image introuvable). Mieux vaut refuser que déployer une image qui n'existe pas.
*/}}
{{- define "guetteur.image" -}}
{{- if not (kindIs "string" .etiquette) -}}
{{- fail (printf "etiquette d'image %v : la mettre entre guillemets dans les valeurs (etiquette: \"%v\")" .etiquette .etiquette) -}}
{{- end -}}
{{ .depot }}:{{ .etiquette }}
{{- end }}

{{/* L'URL de Guetteur vers des sentinelles : redis-sentinel://:mot-de-passe@s0:26379,s1:26379,…/0?sentinelMasterId=maître */}}
{{- define "guetteur.redis.sentinelles" -}}
{{- $nom := .Values.noms.redis -}}
{{- $hotes := list -}}
{{- range $i := until (int .Values.redis.replicas) -}}
{{- $hotes = append $hotes (printf "%s-%d.%s:26379" $nom $i $nom) -}}
{{- end -}}
redis-sentinel://:$(REDIS_PASSWORD)@{{ join "," $hotes }}/0?sentinelMasterId={{ .Values.redis.sentinel.maitre }}
{{- end }}
