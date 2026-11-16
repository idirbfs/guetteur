# Export/import YAML, promotion d'environnement et CLI `schedctl` : conception

Lot L2g. Reprend le vocabulaire de la hiérarchie environnement > application > job : une « application » de
l'interface est une `chain` du code ; ses jobs lui appartiennent (V21) ; le nom est unique par environnement.

## 1. Document YAML (`format: schedctl/1`)

État de **conception** seulement (ce que `PUT /chains/{id}/design` sait écrire), jamais d'identifiant, d'état d'exécution,
de valeur de secret ni d'URL de webhook.

```yaml
format: schedctl/1
environment: DEV            # source, informatif
chains:
  - name: facturation
    description: ...
    groupe: ...
    steps:   [{ref, name, x, y, job: {name, description, type, taskPayload, timeoutSeconds, retryCount,
               retryDelaySeconds, enabled, propagerErreur, agent}}]
    dependencies: [{from, to, condition}]            # from/to = ref d'étape
    triggers: [{scheduleType, cronExpression, cycleSeconds, windowStartTime, windowEndTime,
                calendar, catchUpPolicy, productionDateOffset, enabled}]
    variables: [{name, secret, value}]               # value absente si secret
    alertRule: {onFailure, onOverrun, overrunFactor}  # pas de webhook
```

- Les références inter-environnements se font **par nom** : `agent` (nom de l'agent), `calendar` (nom du calendrier de
  l'environnement cible). Introuvable = 400 `problems` (`ref`, `field`, `message`).
- `taskPayload` n'est exporté qu'avec `JOB:READ` sur l'application (sinon absent).
- Clés inconnues refusées (400) ; document limité à 1 Mio.
- Section absente à l'import = inchangée ; présente = état complet voulu (même règle que la publication).

## 2. API (double mapping `/api/v1` et `/api`)

| Route | Rôle |
|---|---|
| `GET /chains/{id}/export` | YAML d'une chaîne (droit `CHAINE:READ`) |
| `GET /environments/{code}/export` | YAML de toutes les chaînes lisibles de l'environnement |
| `POST /environments/{code}/import?dryRun=&comment=` | corps YAML ; crée ou met à jour chaque chaîne (clé = nom, + groupe dans `_OLD_`) |
| `POST /chains/{id}/promote` | `{to, comment, dryRun, secretValues}` : copie la conception dans l'environnement `to` |
| `POST /environments/{code}/promote` | idem pour toutes les chaînes (ou `chains: [noms]`) |

Réponse : `{dryRun, chains:[{name, action: CREEE|MISE_A_JOUR, chainId, version, steps}]}`.

## 3. Règles

1. **Réutilisation** : l'import construit un `DesignRequest` et appelle `ChainDesignService.publierViaProposition`
   (validation complète avant écriture, verrou de chaîne, version, instantané `chain_version`, audit
   `PUBLISH_CHAIN_DESIGN`). Aucune validation dupliquée.
2. **Droits** : création = droit d'écriture d'environnement (`ChainController.create`) ; mise à jour = `CHAINE:WRITE` et
   `MEP:EXECUTE` sur la chaîne cible ; promotion = en plus `CHAINE:READ` sur la source. La règle
   `proposition-obligatoire` interdit la publication *directe depuis l'éditeur* ; l'import et la promotion sont des
   opérations de mise en production explicites réservées aux titulaires du droit MEP : elles passent par la voie
   « proposition » (`publierViaProposition`), donc le contrôle MEP reste exigé.
3. **Atomicité** : tout le document dans **une** transaction ; la moindre erreur annule toutes les chaînes. `dryRun=true`
   exécute tout puis annule (validation réelle, aucune trace).
4. **Mise à jour** : les étapes sont rapprochées par nom (ids conservés, historique des runs intact), les variables par nom,
   les déclencheurs par (type, cron, cycle) pour garder `lastFiredAt`. Valeur d'une variable secrète existante et
   webhook d'alerte de la cible : conservés (jamais écrasés). Un secret absent de la cible doit être fourni via
   `secretValues` (promotion), sinon 400.
5. **Audit** : `IMPORT_CHAIN` / `PROMOTE_CHAIN` (cible `chain <id>`), détails sans secret, payload ni URL.
6. Pas de migration : aucun changement de schéma.

## 4. CLI `scripts/schedctl`

Script shell (curl, `jq` facultatif) appelant l'API : `export`, `import`, `promote`, `envs`, `chains`, option
`--dry-run`. Configuration : `SCHEDCTL_URL` (défaut `http://localhost:8080`), `SCHEDCTL_TOKEN` (Bearer, si la sécurité est
active), `SCHEDCTL_OPERATOR` (en-tête `X-Operator`). Code de sortie non nul sur toute réponse HTTP >= 400, corps affiché.

## 5. Tests

`PortabiliteTest` (MockMvc, H2) : export sans secret ni webhook, aller-retour création, mise à jour qui conserve les ids,
dry-run sans écriture, document invalide sans écriture partielle, promotion avec agent/calendrier par nom et secret manquant,
refus mêmes environnements ; `SchedctlScriptTest` : syntaxe et aide du script.
