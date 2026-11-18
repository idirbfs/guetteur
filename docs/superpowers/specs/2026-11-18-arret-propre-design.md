# Arrêt propre : vidange du serveur et des agents

Date : 2026-11-18. Statut : validé (conversation), implémentation backend en cours.

## 1. Problème

- **Serveur** : un run SHELL / HTTP / SSH / SQL_SCRIPT / SFTP / EMAIL / MESSAGE s'exécute dans la JVM du pod leader. Au
  redéploiement (SIGTERM, 45 s de grâce), le processus est tué ; le run reste RUNNING puis est réconcilié DONE_KO
  « l'orchestrateur a redémarré » après 20 min (seuil d'orphelin), sans retry.
- **Agent** : désactiver ou désinstaller un agent qui a des runs en cours répond 409 (ou `forcer`) ; une mise à jour
  est livrée au superviseur immédiatement, même si des scripts tournent.

Attendu (modèle VTOM) : **on vide, puis on arrête**. Plus aucun nouveau run n'est confié à l'instance ou à l'agent ;
quand ses runs en cours sont finis, l'arrêt (ou la mise à jour) a lieu.

## 2. Serveur

### 2.1 Registre des instances

Table `instance_serveur` : une ligne par démarrage de JVM (`id` = identifiant du lease, `<pod>-<4 hex>`), `pod`,
`demarree_le`, `battement_le`, `etat` (`ACTIVE`, `VIDANGE_DEMANDEE`, `VIDANGE`, `VIDEE`, `ARRETEE`), `vidange_depuis`.
Battement toutes les 5 s (fil dédié). Une instance est **vivante** si `etat <> 'ARRETEE'` et battement de moins de 30 s.

### 2.2 Propriété des runs

Colonne `run.instance_id` : posée par le CAS `PENDING -> RUNNING` du moteur (`markRunning`, `markRunningLot`) avec
l'identifiant de l'instance qui lance. Les runs AGENT (remise à l'agent) ne la portent pas.

### 2.3 Vidange

Entrée en vidange, par SIGTERM (arrêt du contexte Spring, phase la plus haute : avant l'arrêt du serveur web) ou par
l'opérateur (`POST /api/v1/instances/{id}/vidange`, relu par l'instance visée à son battement) :

1. l'instance ne prend plus le lease moteur et **libère** celui qu'elle détient : l'autre réplique devient leader au
   tick suivant et lance les nouveaux runs ; l'instance ne lance plus rien ;
2. readiness `REFUSING_TRAFFIC` : l'UI et l'API partent vers l'autre réplique ;
3. les sessions WebSocket des agents tenues par l'instance sont fermées (« going away ») : les agents se reconnectent
   à l'autre réplique ; leurs scripts continuent ;
4. attente de la fin de ses runs locaux (`status = 'RUNNING' and instance_id = moi`), au plus
   `scheduler.vidange.max-secondes` (900 par défaut) ;
5. au-delà : `abort` (processus tué) puis échec du run par le chemin normal (`handleFailure` : retries, puis DONE_KO)
   avec le motif « arrêt de l'instance … pendant l'exécution ».

Fin : `ARRETEE` (SIGTERM, la JVM s'arrête) ou `VIDEE` (vidange manuelle : l'instance reste en vie, sans travail, jusqu'à
son arrêt ou `POST /instances/{id}/reprendre`). Une vidange manuelle est refusée (409) si aucune autre instance n'est
vivante et active : le service ne doit jamais se vider entièrement à la main.

### 2.4 Orphelins

`reconcileOrphans` : un run local RUNNING dont `instance_id` désigne une instance **non vivante** (crash, OOM, arrêt
au-delà de la grâce) échoue immédiatement par `handleFailure` (retries appliqués), motif « instance … arrêtée ». Un run
sans `instance_id` (antérieur) garde l'ancien seuil d'âge.

### 2.5 Kubernetes

`terminationGracePeriodSeconds: 960`, `spring.lifecycle.timeout-per-shutdown-phase=16m`, sondes sur
`/actuator/health/readiness` et `/actuator/health/liveness` (la liveness reste UP pendant la vidange). `maxSurge: 1`,
`maxUnavailable: 0` (inchangé) : le nouveau pod est prêt avant que l'ancien se vide.

## 3. Agent

Colonnes `agent.vidange_depuis` et `agent.suspendu_par_vidange`.

- **Mise à jour** : la demande pose la suspension (plus aucune remise) et `vidange_depuis`. Tant que l'agent a des runs
  remis non terminés, l'ordre servi au superviseur ne contient pas la mise à jour (état `AUCUNE`, pas de paquet) ; à
  zéro run, l'ordre est livré tel quel. Réussite, échec, annulation ou abandon : la suspension posée par la vidange est
  levée.
- **Désactivation / désinstallation** avec `vidange: true` : plus de 409 quand des runs tournent ; suspension posée, et
  l'ordre servi garde l'agent actif (et non désinstallé) jusqu'à zéro run. `forcer` garde son sens (immédiat).
- Vues : `enVidange` (vidange en cours et runs restants) et `vidangeDepuis` ; le compteur de runs en cours existe déjà
  (temps réel).

### 3.1 Arrêt de l'agent lui-même

`systemctl stop|restart` ou arrêt du service Windows : l'agent envoie `VIDANGE` (et `vidange: true` dans le BONJOUR
d'une reconnexion pendant l'arrêt), attend ses scripts (`vidange.max-secondes`, 900 s), puis s'arrête. Le serveur pose
la même vidange (suspension, `vidange_depuis`) et la termine au BONJOUR suivant hors vidange, sauf mise à jour en cours
ou agent à retirer. Un arrêt par le superviseur sur ordre du serveur n'attend pas (marqueur `arret-sans-vidange`).

## 4. Hors périmètre (suite)

- Front : bouton « Arrêter après vidage » sur l'écran de supervision des agents, écran « Instances du serveur ».
- Réveil inter-répliques : un run fini sur l'instance en vidange est vu par le nouveau leader au tick rapide (2 s).
