# Ressources (mutex / quotas) et priorités — conception

Jalon 3, style VTOM « ressources ». Migration `V26__ressources_priorites.sql`.

## Modèle
- `ressource` : rattachée à un **environnement** (comme les connexions), nom unique par environnement (insensible à la casse),
  `type` `MUTEX` (capacité 1) ou `QUOTA` (capacité N >= 1), `ttl_secondes` (défaut 3600).
- `job_ressource (job_id, ressource_id, quantite)` : ce que consomme un run du job. Un mutex se consomme par 1. La quantité
  ne peut pas dépasser la capacité. La ressource doit être de l'environnement de la chaîne du job.
- `ressource_jeton (run_id, ressource_id, quantite, acquis_le)` : jetons détenus. Clé primaire `(run_id, ressource_id)`
  (une acquisition rejouée est idempotente). Occupation = somme des quantités.
- `job.priorite` (entier, défaut 0, plus grand = plus prioritaire) ; `run.motif_attente` (texte, nul sauf attente).
  Priorité portée par le **job** seulement (la chaîne n'en a pas : un job est propre à une chaîne depuis V21).

## Acquisition (tout ou rien, sans interblocage)
`RessourceService.acquerir(run)` en transaction `REQUIRES_NEW`, dans `RunScheduler.processRun` (cas `PENDING`), après les
gardes (retry différé, limite K8s, statut relu) et avant `executor.dispatch` :
1. pas de ressource sur le job : rien (chemin chaud, une requête) ;
2. jetons déjà détenus par ce run : succès (idempotent, reprise après crash) ;
3. verrou de ligne (`FOR UPDATE`) des ressources voulues **par id croissant** : ordre global unique, donc aucun interblocage,
   et exclusion entre fils et entre répliques (le verrou et l'insertion sont dans la même transaction) ;
4. si une seule ne peut pas fournir sa quantité : rien n'est pris, motif « en attente de la ressource X » posé sur le run
   (`UPDATE` ciblé, seulement s'il change) ;
5. sinon insertion de tous les jetons, motif effacé.
Après `dispatch`, si le run est resté `PENDING` (échec de lancement, retry), les jetons sont rendus. Les runs à remise
externe (AGENT) gardent leurs jetons jusqu'à leur fin (réservation), bornés par le TTL.

## Libération
- Immédiate dans `RunStateService` (fin DONE_OK/DONE_KO/SKIPPED/ABORTED via les CAS, et retour en PENDING pour retry).
- Balayage au tick (`balayer`, avant l'avancement) : jetons dont le run n'est plus `PENDING`/`RUNNING` (chemins qui
  n'ont pas appelé la libération : action opérateur, crash), et jetons d'un run `PENDING` plus vieux que le TTL de la
  ressource (réservation périmée). Un jeton de run `RUNNING` n'expire jamais seul : `reconcileOrphans` termine le run orphelin,
  le balayage suivant libère. Le balayage est idempotent et sûr sur toute réplique.

## Priorités
Dans une passe, les productions sont triées par meilleure priorité de leurs runs prêts (décroissante), puis ordre d'origine
(ancienneté) ; dans une production, les runs par priorité décroissante puis id. Tri stable : priorités égales = ordre inchangé.
L'ordre de `dispatch` fixe l'ordre d'entrée dans le pool `scheduler.worker-threads` et l'ordre d'acquisition des ressources.
Limite connue : une demande de grosse quantité peut attendre derrière des petites de même priorité (pas de réservation
anticipée).

## API
`/api/v1/ressources` et `/api/ressources` : `GET ?environmentId=` (avec occupation courante : jetons, détenteurs, runs en
attente), `GET /{id}`, `POST`, `PUT /{id}`, `DELETE /{id}` (409 si utilisée par un job ou si des jetons sont détenus).
Droit : nouveau `TypeDroit.RESSOURCE` (READ/WRITE, d'environnement comme `CONNEXION`). Audit `CREATE/UPDATE/DELETE_RESSOURCE`
(cible `ressource <id>`). Métriques : `scheduler_ressource_jetons_utilises{ressource}`, `scheduler_ressource_attente_runs`,
`scheduler_ressource_refus_total`, `scheduler_ressource_acquisitions_total`.

## Éditeur de conception
`JobRequest` gagne `priorite` et `ressources` (`[{ressourceId, quantite}]`) : `ressources` absent = inchangé, liste =
état complet. Validé avant écriture (existence, même environnement, quantité, doublons), appliqué dans la transaction de
publication, tracé dans l'audit et dans l'instantané `chain_version` (`priorite`, `ressources` par NOM de ressource). Le
retour arrière reconstruit les ressources par nom (introuvable : problème signalé).
