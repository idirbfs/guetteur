#!/usr/bin/env bash
# Prépare Keycloak (realm « infra ») pour l'ordonnanceur : client public app0000-ui (code + PKCE S256), groupe
# « ordonnanceur » (+ membre), mapper « groups » sur le scope dédié du client UNIQUEMENT. Idempotent : un second passage
# ne modifie rien. Ne touche à aucun autre client : leurs mappers et scopes sont comparés avant/après (échec si écart).
#
#   KC_ADMIN_USER=… KC_ADMIN_PASSWORD=… KC_CA=/chemin/rootCA.pem [KC_RESOLVE=192.168.20.10] scripts/keycloak-ordonnanceur.sh
#
# Variables : KC_URL (défaut https://keycloak.homelab.local/auth), KC_REALM (infra), KC_MEMBRE (mbelfares),
# KC_HOTES_UI (hôtes de l'interface), KC_CA (CA mkcert), KC_RESOLVE (IP pour --resolve si le DNS ne répond pas).
set -euo pipefail

: "${KC_ADMIN_USER:?KC_ADMIN_USER requis}"
: "${KC_ADMIN_PASSWORD:?KC_ADMIN_PASSWORD requis}"
KC_URL="${KC_URL:-https://keycloak.homelab.local/auth}"
KC_REALM="${KC_REALM:-infra}"
KC_MEMBRE="${KC_MEMBRE:-mbelfares}"
# hôtes sous lesquels l'interface est servie (séparés par des espaces)
KC_HOTES_UI="${KC_HOTES_UI:-app0000-ui.homelab.local app0000-ui.idir-belfares.fr}"
CLIENT_ID="app0000-ui"
GROUPE="ordonnanceur"

HOTE="${KC_URL#*://}"; HOTE="${HOTE%%/*}"; HOTE_SEUL="${HOTE%%:*}"
PORT=443; [[ "$KC_URL" == http://* ]] && PORT=80
[[ "$HOTE" == *:* ]] && PORT="${HOTE##*:}"
CURL=(curl -sS --fail-with-body --max-time 30)
[[ -n "${KC_CA:-}" ]] && CURL+=(--cacert "$KC_CA")
[[ -n "${KC_RESOLVE:-}" ]] && CURL+=(--resolve "${HOTE_SEUL}:${PORT}:${KC_RESOLVE}")

TOKEN=$("${CURL[@]}" -d grant_type=password -d client_id=admin-cli -d "username=$KC_ADMIN_USER" \
  --data-urlencode "password=$KC_ADMIN_PASSWORD" "$KC_URL/realms/master/protocol/openid-connect/token" \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)["access_token"])')
ADMIN="$KC_URL/admin/realms/$KC_REALM"
api() { local m="$1" p="$2"; shift 2; "${CURL[@]}" -X "$m" -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' "$@" "$ADMIN$p"; }
jq_py() { python3 -c "import sys,json; d=json.load(sys.stdin); $1"; }

# Empreinte des autres clients (mappers + scopes par défaut/optionnels) : doit rester identique.
empreinte_autres() {
  python3 - "$TOKEN" "$ADMIN" "${KC_CA:-}" "${KC_RESOLVE:-}" "$HOTE_SEUL" "$PORT" <<'PY'
import sys, json, hashlib, subprocess
token, admin, ca, resolve, hote, port = sys.argv[1:7]
def get(p):
    c = ["curl","-sS","--fail-with-body","--max-time","30","-H",f"Authorization: Bearer {token}"]
    if ca: c += ["--cacert", ca]
    if resolve: c += ["--resolve", f"{hote}:{port}:{resolve}"]
    return json.loads(subprocess.check_output(c + [admin + p]))
res = {}
for cl in get("/clients?max=500"):
    if cl["clientId"] == "app0000-ui":
        continue
    d = get(f"/clients/{cl['id']}")
    res[cl["clientId"]] = hashlib.sha256(json.dumps({
        "mappers": sorted(d.get("protocolMappers") or [], key=lambda m: m["name"]),
        "def": sorted(d.get("defaultClientScopes") or []), "opt": sorted(d.get("optionalClientScopes") or []),
        "redirect": sorted(d.get("redirectUris") or []), "flows": [d.get("standardFlowEnabled"), d.get("publicClient")],
    }, sort_keys=True).encode()).hexdigest()
print(json.dumps(res, sort_keys=True))
PY
}
AVANT=$(empreinte_autres)

# --- client public app0000-ui ---
VOULU=$(python3 - "$CLIENT_ID" "$KC_HOTES_UI" <<'PY'
import sys, json
cid, hotes = sys.argv[1], sys.argv[2].split()
print(json.dumps({
  "clientId": cid, "name": "Ordonnanceur (interface)", "protocol": "openid-connect", "enabled": True,
  "publicClient": True, "standardFlowEnabled": True, "implicitFlowEnabled": False, "directAccessGrantsEnabled": False,
  "serviceAccountsEnabled": False,
  # l'interface envoie l'origine seule (sans « / » final) : `https://h` ET `https://h/*`
  "redirectUris": [u for h in hotes for u in (f"https://{h}", f"https://{h}/*")] + ["http://localhost:4200", "http://localhost:4200/*"],
  "webOrigins": [f"https://{h}" for h in hotes] + ["http://localhost:4200"],
  "attributes": {"pkce.code.challenge.method": "S256"},
}))
PY
)
UUID=$(api GET "/clients?clientId=$CLIENT_ID" | jq_py 'print(d[0]["id"] if d else "")')
if [[ -z "$UUID" ]]; then
  api POST /clients -d "$VOULU" >/dev/null
  UUID=$(api GET "/clients?clientId=$CLIENT_ID" | jq_py 'print(d[0]["id"])')
  echo "client $CLIENT_ID : créé"
else
  DIFF=$(api GET "/clients/$UUID" | python3 -c "
import sys,json
a=json.load(sys.stdin); v=json.loads('''$VOULU''')
d=[k for k in v if k!='attributes' and (sorted(a.get(k) or []) if isinstance(v[k],list) else a.get(k))!=(sorted(v[k]) if isinstance(v[k],list) else v[k])] + [k for k,x in v['attributes'].items() if a.get('attributes',{}).get(k)!=x]
print(' '.join(d))")
  if [[ -n "$DIFF" ]]; then
    api PUT "/clients/$UUID" -d "$(api GET "/clients/$UUID" | python3 -c "
import sys,json
a=json.load(sys.stdin); v=json.loads('''$VOULU''')
attrs=a.get('attributes',{}); attrs.update(v.pop('attributes')); a.update(v); a['attributes']=attrs
print(json.dumps(a))")" >/dev/null
    echo "client $CLIENT_ID : mis à jour ($DIFF)"
  else
    echo "client $CLIENT_ID : inchangé"
  fi
fi

# --- groupe « ordonnanceur » ---
GID=$(api GET "/groups?search=$GROUPE&exact=true" | jq_py "print(next((g['id'] for g in d if g['name']=='$GROUPE'), ''))")
if [[ -z "$GID" ]]; then
  api POST /groups -d "{\"name\":\"$GROUPE\"}" >/dev/null
  GID=$(api GET "/groups?search=$GROUPE&exact=true" | jq_py "print(next(g['id'] for g in d if g['name']=='$GROUPE'))")
  echo "groupe $GROUPE : créé"
else
  echo "groupe $GROUPE : inchangé"
fi

# --- membre (PUT idempotent : seulement s'il n'y est pas déjà) ---
UID_MEMBRE=$(api GET "/users?username=$KC_MEMBRE&exact=true" | jq_py 'print(d[0]["id"] if d else "")')
if [[ -z "$UID_MEMBRE" ]]; then
  echo "utilisateur $KC_MEMBRE introuvable dans le realm $KC_REALM" >&2; exit 1
fi
if api GET "/users/$UID_MEMBRE/groups" | jq_py "sys.exit(0 if any(g['id']=='$GID' for g in d) else 1)"; then
  echo "membre $KC_MEMBRE : inchangé"
else
  api PUT "/users/$UID_MEMBRE/groups/$GID" >/dev/null
  echo "membre $KC_MEMBRE : ajouté au groupe $GROUPE"
fi

# --- mapper « groups » : scope dédié du client seulement (jamais un scope partagé du realm) ---
MAPPER='{"name":"groups","protocol":"openid-connect","protocolMapper":"oidc-group-membership-mapper","config":{"claim.name":"groups","full.path":"false","id.token.claim":"true","access.token.claim":"true","userinfo.token.claim":"true"}}'
MID=$(api GET "/clients/$UUID/protocol-mappers/models" | jq_py "print(next((m['id'] for m in d if m['name']=='groups'), ''))")
if [[ -z "$MID" ]]; then
  api POST "/clients/$UUID/protocol-mappers/models" -d "$MAPPER" >/dev/null
  echo "mapper groups : créé"
else
  echo "mapper groups : inchangé"
fi

APRES=$(empreinte_autres)
if [[ "$AVANT" != "$APRES" ]]; then
  echo "ERREUR : un autre client du realm a changé pendant l'exécution !" >&2
  diff <(echo "$AVANT" | python3 -m json.tool) <(echo "$APRES" | python3 -m json.tool) >&2 || true
  exit 2
fi
echo "autres clients du realm : inchangés ($(echo "$APRES" | python3 -c 'import sys,json; print(len(json.load(sys.stdin)))') vérifiés)"
echo
echo "console-utilisateurs-url : ${KC_URL}/admin/master/console/#/$KC_REALM/groups/$GID/members"
