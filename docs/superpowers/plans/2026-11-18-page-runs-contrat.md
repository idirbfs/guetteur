# Page Runs — contrat d'API (back ⇄ front)

Figé le 2026-11-18 pour paralléliser back et front. Les deux côtés s'y conforment ; tout écart est un défaut.

## Filtres (paramètres de requête, communs aux deux routes)

| Paramètre | Forme | Notes |
|---|---|---|
| `du`, `au` | instant ISO-8601 (`2026-11-18T10:00:00Z`) | défaut : `au` = maintenant, `du` = `au` − 1 h |
| `statuts` | `DONE_OK,DONE_KO,…` (`RunStatus`) | liste séparée par des virgules |
| `types` | `SHELL,AGENT,…` (`JobType`) | |
| `applications` | codes d'application | |
| `environnements` | codes d'environnement | |
| `chaines`, `jobs`, `agents` | identifiants numériques | |
| `instances` | identifiants d'instance (texte) | |
| **liste seulement** : `codeSortie` (entier), `tentativesMin` (entier), `dureeMin`, `dureeMax`, `retardMin` (ms), `texte` (nom de job ou de chaîne, sous-chaîne, casse ignorée), `detailsTexte` (sous-chaîne des détails ; 400 si la période dépasse 7 jours), `forces` (`true` : runs forcés OK), `orphelins` (`true` : détails commençant par « Réconcilié ») | | ignorés par les statistiques, cités dans `filtresIgnores` |

Erreurs : 400 `{ "error": "…" }` (paramètre invalide, `taille` > 200, `du` ≥ `au`, `detailsTexte` sur plus de 7 jours).

## `GET /api/v1/runs`

Paramètres en plus : `tri` = `debut` (défaut) | `fin` | `duree` | `retard` (toujours décroissant), `taille` (1..200, défaut 50), `curseur` (opaque, rendu par la page précédente).
Période : runs dont `started_at` est dans `[du, au[` (tri `debut`) ; les runs jamais démarrés (sautés) ne sont listés que par le tri `fin` (période sur `ended_at`).

```json
{ "lignes": [ {
    "id": 1, "productionId": 2, "dateProduction": "2026-11-18", "chaineId": 3, "chaine": "nom", "application": "CODE", "environnement": "PROD",
    "jobId": 4, "job": "nom", "type": "SHELL", "statut": "DONE_OK", "tentative": 1,
    "debut": "2026-11-18T10:00:00Z", "fin": "2026-11-18T10:00:04Z", "dureeMs": 4000, "retardMs": 120,
    "codeSortie": 0, "agent": "minipc1", "instance": "app-79fb-40c1", "extrait": "200 premiers caractères des détails"
  } ],
  "suivant": "curseur-opaque-ou-null" }
```
Champs absents → `null`. `dateProduction` (ajout du 2026-11-18, demandé par le front) : date de production de la production du run, pour l'ouvrir au bon jour.

## `GET /api/v1/runs/statistiques`

```json
{
  "indicateurs": { "total": 0, "ok": 0, "ko": 0, "sautes": 0, "arretes": 0, "tauxSucces": 0.99, "relances": 0,
    "dureeMoyMs": 0, "dureeP50Ms": 0, "dureeP95Ms": 0, "dureeP99Ms": 0, "dureeMaxMs": 0,
    "retardMoyMs": 0, "retardP50Ms": 0, "retardP95Ms": 0, "retardP99Ms": 0, "retardMaxMs": 0, "debitParMinute": 0.0 },
  "enCours": { "enAttente": 0, "enCours": 0, "parType": { "SHELL": 0 },
    "parAgent": [ { "id": 1, "nom": "minipc1", "n": 0 } ], "parInstance": [ { "id": "app-…", "n": 0 } ],
    "plusAncienDebut": "2026-11-18T09:00:00Z" },
  "pas": "MINUTE",
  "series": [ { "t": "2026-11-18T10:00:00Z", "ok": 0, "ko": 0, "sautes": 0, "arretes": 0, "demarres": 0,
    "dureeP50Ms": 0, "dureeP95Ms": 0, "retardP50Ms": 0, "retardP95Ms": 0 } ],
  "repartitions": { "statut": [ { "cle": "DONE_OK", "libelle": "DONE_OK", "n": 0 } ], "type": [], "application": [],
    "environnement": [], "agent": [], "instance": [] },
  "classements": { "jobsLongs": [ { "id": 4, "libelle": "job", "chaine": "chaîne", "valeur": 9100, "n": 120 } ],
    "jobsEchecs": [], "jobsRetards": [], "jobsFrequents": [], "chainesEchecs": [] },
  "histogrammeDuree": { "bornesMs": [100, 500, 1000, 2000, 5000, 10000, 30000, 60000, 300000, 900000, 3600000, null],
    "nombres": [0,0,0,0,0,0,0,0,0,0,0,0] },
  "histogrammeRetard": { "bornesMs": [50, 100, 250, 500, 1000, 2000, 5000, 10000, 30000, 60000, 300000, null],
    "nombres": [0,0,0,0,0,0,0,0,0,0,0,0] },
  "filtresIgnores": [ "codeSortie" ]
}
```
- Centiles approchés (histogrammes) : `null` s'il n'y a aucune donnée. `tauxSucces` = ok / (ok + ko), `null` si 0.
- `pas` : `MINUTE` si la période ≤ 6 h, `HEURE` ≤ 14 jours, `JOUR` au-delà ; plus grossier si `du` est ancien (tables fines purgées) : au moins `HEURE` si `du` a plus de 48 h, `JOUR` s'il a plus de 14 jours. Période maximale 400 jours, listes de filtres de 200 valeurs au plus (400 sinon). `series` triée par `t`, sans trou (tranches vides à 0).
- Classements : 10 lignes au plus. `jobsLongs` / `jobsRetards` : `valeur` = p95 en ms ; `jobsEchecs` / `chainesEchecs` : `valeur` = nombre de KO ; `jobsFrequents` : `valeur` = nombre de runs.
- `repartitions.*[].cle` : valeur à reposer dans le filtre correspondant (statut, type, code d'application, code d'environnement, id d'agent, id d'instance).

## Temps réel

Trame WebSocket `{"type":"RUNS_UPDATED","ts":"…"}` (au plus toutes les 2 s par réplique). Côté front : `Indice.runs?: boolean` (vrai sur `RUNS_UPDATED`, à la connexion et en repli), comme `instances`.
