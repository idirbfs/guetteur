# Agents d'exécution distants — conception

Date : 2026-11-14. Statut : à valider par le demandeur (relue par un relecteur « implémenteur », questions tranchées).

## 1. Intention

Le demandeur veut faire exécuter par APP0000 des **scripts présents sur des machines distantes**, à la manière des agents
Visual TOM (VT-CS, process `bdaemon`) : un petit démon installé sur chaque machine reçoit les ordres du moteur, lance le
script **localement** et rend compte. Le serveur garde seul l'ordonnancement (calendrier, dépendances, reprises) ;
l'agent n'exécute et ne décide rien d'autre.

Ce qui compte le plus pour lui, dans l'ordre :

1. **Une coupure réseau ne casse rien.** Si la connexion serveur–agent tombe, les scripts en cours **vont au bout** sur
   la machine de l'agent, et l'agent **continue de statuer** sur eux (code retour, heure de fin). À la reconnexion, tout
   remonte et la chaîne reprend son cours.
2. **L'état est immédiat** : à l'instant où un script démarre ou se termine, la base et l'écran changent.
3. **Un tableau de bord des agents** : état coloré (vert, orange, rouge…), version, dernier contact, charge.
4. **Suspendre / reprendre** un agent depuis l'interface.

Le ciblage est **un agent précis par job** (pas de groupe ni de répartition).

## 2. Objectifs, non-objectifs, anti-objectifs

### Objectifs

- Nouveau type de job `AGENT` : script local à une machine, désignée par le nom de son agent.
- Agent Java 21 autonome, dépôt séparé, installé comme service systemd.
- Résultats jamais perdus pendant une coupure, ni pendant un redémarrage du back.
- Page « Agents » dans l'UI (état, version, suspension, jeton) et champ « agent » dans l'écran de job.
- Métrique Prometheus et panneau Grafana de l'état des agents.

### Non-objectifs (v1)

- Démarrer / arrêter le **process** de l'agent depuis l'UI (seulement suspendre / reprendre ; le process se gère par
  systemd sur la machine).
- Changement d'identité (exécuter sous un autre utilisateur que celui du service agent) : demande root, plus tard.
- Logs en direct ligne à ligne dans l'UI. Seul l'**état** est temps réel ; la fin de la sortie remonte avec le résultat.
- Groupes d'agents, répartition de charge, bascule automatique vers un autre agent.
- Agent Windows (le code reste portable, mais seul Linux est testé et packagé).
- Mise à jour automatique des agents.
- Mode autonome (agent qui ordonnance seul, type VT-CN).

### Anti-objectifs (échec même si « ça marche »)

- **Un script exécuté deux fois** pour un même lancement (ordre reçu deux fois, reconnexion, relance automatique pendant
  une coupure).
- **Un résultat perdu** : un script fini pendant une coupure dont le statut n'arrive jamais en base.
- **Un run passé en échec par le serveur parce que l'agent est injoignable** : le serveur attend (décision du demandeur).
- Quiconque atteint l'API peut lancer un script arbitraire sur une machine (voir §6, répertoire autorisé).
- Un jeton d'agent lisible en base, dans l'audit, dans les journaux ou dans l'instantané de chaîne.

## 3. Contraintes

- Back : Java 21, Spring Boot 3.4, PostgreSQL + Flyway, SQL compatible H2 (`MODE=PostgreSQL`) et PostgreSQL ; nouvelle
  migration **`V13__agents.sql`** (V12 est la dernière sur `main`) ; l'ancien `V6__agent_nodes.sql` du `git stash` est
  **abandonné** (colonnes jamais lues, pas de clé étrangère, aucun traitement de l'agent mort).
- Contrôleurs sur deux préfixes `/api/v1/...` et `/api/...`.
- Transitions d'état uniquement par `RunStateService` (CAS `REQUIRES_NEW`), jamais dans une transaction englobante.
- Le temps réel de l'UI existe déjà : tout CAS de run publie un événement (`PublicateurTempsReel`), relayé entre
  répliques par l'outbox `realtime_event` (V12). Un résultat d'agent passé par `RunStateService` arrive donc à l'écran
  sans travail supplémentaire.
- Le back peut tourner en **2 répliques** (lease `EngineLease` ; seule la détentrice fait le tick). Aujourd'hui
  `replicas: 1`, mais la conception doit tenir avec 2.
- Ingress Nginx `app0000.homelab.local`, aujourd'hui en HTTP seul. Les agents passent par l'ingress ⇒ **TLS obligatoire**
  sur ce point d'entrée (certificat mkcert, comme Gitea). Délai d'inactivité Nginx par défaut : 60 s.
- Sécurité de l'API désactivée par défaut (homelab). L'authentification des agents est **indépendante** et toujours
  active (jeton par agent), même quand `scheduler.security.enabled=false`.
- Documentation, code, messages en français. Tests JUnit 5, sans Mockito (JDK 27 sur la machine de dev).

## 4. Approches envisagées

| | Approche | Verdict |
|---|---|---|
| **A** | **L'agent ouvre un WebSocket vers le back (via l'ingress) et le garde ouvert** ; ordres poussés par le serveur, résultats et battements envoyés par l'agent | **Retenue** par le demandeur |
| B | HTTP en attente longue : l'agent interroge `GET /ordres` (gardé ouvert ≤ 25 s) et poste ses résultats | Écartée : « en ligne » déduit des requêtes, arrêt différé ; plus simple mais moins direct |
| C | Le serveur se connecte à l'agent (comme VTOM : port en écoute sur chaque machine) | Écartée : port entrant + certificat sur chaque machine, le back (pods) doit joindre chaque machine, l'agent doit authentifier le serveur. Le demandeur l'a envisagée pour « allumer / éteindre » l'agent ; il s'agit en fait de **suspendre / reprendre**, possible quel que soit le sens |
| — | gRPC en flux bidirectionnel | Écartée : dépendances et HTTP/2 dans l'ingress, sans gain |

Dans toutes les approches, la robustesse aux coupures vient du **journal sur disque de l'agent + accusés de réception +
base comme seule vérité**, pas du transport.

## 5. Architecture

```
 Machine distante                                   Kubernetes (namespace app0000)
┌──────────────────────────────┐   wss (TLS)    ┌──────────────────────────────────────────┐
│ app0000-agent (systemd)      │ ─────────────▶ │ Ingress Nginx app0000.homelab.local       │
│  • connexion + battements    │                │   └▶ Service app ─▶ réplique 1 / 2         │
│  • exécuteur de scripts      │ ◀───────────── │       AgentWebSocketHandler                │
│  • journal sur disque        │   ordres       │       AgentRegistry (sessions locales)     │
│  • répertoire autorisé       │                │       AgentExecutor (JobType.AGENT)        │
└──────────────────────────────┘                │       RunStateService (CAS) ─▶ PostgreSQL  │
                                                │       PublicateurTempsReel ─▶ UI           │
                                                └──────────────────────────────────────────┘
```

Principe : **la base est la seule vérité**. Un run `AGENT` passe `PENDING → RUNNING` par CAS côté serveur au moment où
l'ordre est **remis** à l'agent (voir §7). Toute réplique qui tient la connexion d'un agent peut lui remettre ses
ordres et appliquer ses résultats ; aucune ne garde d'état qui ne soit pas en base, hormis la session WebSocket.

### 5.1 Deux répliques

- L'agent est connecté à **une** réplique (celle que l'ingress a choisie). Elle enregistre en base
  `agent.replique_connectee` + `agent.connecte_depuis`.
- Le tick (sur la détentrice du lease) **ne parle jamais directement** à un agent. Pour un run `AGENT` prêt, il le
  laisse `PENDING` ; `run.agent_id` est figé à la remise (copie de `job.agent_id`, *choix de conception* : les runs
  sont créés `PENDING` par plusieurs chemins — relance, reprise, retry —, la remise est le seul point de passage commun) ; la remise est faite par la réplique connectée.
- La réplique connectée est réveillée : (a) localement par l'événement temps réel du run (`RUN_UPDATED`, statut
  `PENDING`) ; (b) depuis l'autre réplique par l'outbox `realtime_event` déjà en place ; (c) en filet de sécurité, par
  une relecture toutes les 5 s des runs `PENDING` de ses agents. Attention : `RelaisOutbox.lire()` ne lit rien sans
  session UI ouverte (`concentrateur.nombre() == 0`) ; la condition doit inclure les sessions d'agents. Délai visé : < 1 s dans les cas (a)/(b).
- Les résultats envoyés par l'agent sont appliqués par CAS par la réplique qui les reçoit, quelle qu'elle soit.

## 6. Agent (dépôt `spring-boot/APP0000-AGENT`)

- **Java 21, sans framework** : client WebSocket du JDK (`java.net.http`), Jackson pour le JSON, `ProcessBuilder` pour
  les scripts, journalisation `java.util.logging` vers un fichier. Un seul jar exécutable (plugin shade), lancé par
  `java -jar`. Démarrage en moins d'une seconde.
- **Installation** : jar dans `/opt/app0000-agent/`, configuration `/etc/app0000-agent/agent.properties`, unité systemd
  `app0000-agent.service` (utilisateur dédié `app0000-agent`, `Restart=always`). Le dépôt fournit l'unité, un exemple
  de configuration et un script `installer.sh`.
- **Configuration** :
  - `serveur.url` : `wss://app0000.homelab.local/api/v1/agents/connexion`
  - `agent.nom` : nom déclaré dans l'UI
  - `agent.jeton.fichier` : fichier contenant le jeton (droits 600), jamais le jeton en clair dans `agent.properties`
  - `tls.ca` : certificat de la CA (mkcert) si elle n'est pas dans le magasin Java
  - `scripts.repertoires` : liste des répertoires autorisés (ex. `/opt/scripts`)
  - `journal.repertoire` : `/var/lib/app0000-agent`
  - `sorties.repertoire` : où garder stdout/stderr complets (ex. `/var/log/app0000-agent/runs`), purge après 30 j
  - `runs.max` : limite locale de sécurité (défaut 50), indépendante de la limite fixée par le serveur
- **Répertoire autorisé** : l'agent refuse tout script dont le chemin réel (`toRealPath`, liens résolus) n'est pas sous
  un répertoire autorisé, ou qui n'est pas un fichier exécutable. Refus = résultat `REFUSE` (run en échec avec le motif).
  Garde-fou essentiel tant que l'API est ouverte.
- **Exécution** : `ProcessBuilder(script, args…)` — **jamais** via `sh -c` ; répertoire de travail = répertoire du
  script ; variables reçues passées en environnement (en plus de l'environnement du service), comme pour SHELL ;
  stdout et stderr écrits dans `sorties.repertoire/<runId>-<lancement>.out|.err` ; délai maximal reçu dans `LANCER`
  (`job.timeoutSeconds`) : dépassé ⇒ groupe de processus tué, `FINI` motif `DELAI`. Le délai court même pendant une
  coupure (c'est l'agent qui le mesure).
- **Version** : `agent.version` (version du jar, depuis le manifeste) et `protocole` (entier, 1 pour cette conception)
  envoyés à la connexion, avec Java, OS, nom d'hôte.

### 6.1 Journal sur disque

Fichier d'ajout seul `journal.log` (une ligne JSON par événement, `fsync` après chaque écriture) + compactage au
démarrage et toutes les heures. Événements : `RECU(lancementId, runId, …)`, `DEMARRE(lancementId, pid, ts)`,
`FINI(lancementId, code, ts, finSortie)`, `ACQUITTE(lancementId)`.

- Un lancement reçu dont le `lancementId` est déjà au journal n'est **pas** relancé : l'agent renvoie son état connu.
- Un résultat `FINI` non `ACQUITTE` est renvoyé à chaque (re)connexion jusqu'à accusé du serveur.
- Au démarrage de l'agent, un lancement `DEMARRE` sans `FINI` dont le process n'existe plus (machine redémarrée, agent
  tué) devient `FINI` avec code `-1` et motif « interrompu par l'arrêt de l'agent ». Si le process existe encore
  (agent seul redémarré, script détaché), l'agent le **réadopte** et attend sa fin (PID + heure de démarrage vérifiés
  pour ne pas confondre avec un PID réutilisé).
- Les scripts sont lancés **détachés de l'agent** (nouveau groupe de processus via `setsid`, sortie vers fichiers) : un
  redémarrage de l'agent seul ne tue pas les scripts en cours. L'unité systemd utilise `KillMode=process` (sinon
  `systemctl restart` tuerait tout le groupe de contrôle).
- *Choix de conception :* chaque script passe par un **lanceur fixe** livré avec l'agent
  (`/opt/app0000-agent/lanceur.sh <fichier-code> <script> <args…>`) qui exécute `"$@"` puis écrit le code retour dans
  `<fichier-code>`. Ce n'est pas `sh -c` : script et arguments restent des éléments `argv`, jamais interprétés, donc
  sans injection. Grâce à ce fichier, un script réadopté après redémarrage de l'agent rend son vrai code retour.

## 7. Protocole (WebSocket, messages JSON, `protocole = 1`)

Connexion : `GET wss://…/api/v1/agents/connexion` (et `/api/agents/connexion`), en-tête
`Authorization: Bearer <jeton>` (le client JDK sait poser un en-tête). Le serveur identifie l'agent par l'empreinte
SHA-256 du jeton ; jeton inconnu ou agent supprimé ⇒ refus 401.

| Sens | Message | Contenu | Effet |
|---|---|---|---|
| A→S | `BONJOUR` | nom, version, protocole, java, os, hôte, `enCours` (lancements vivants), `resultats` (non acquittés) | Le serveur vérifie le protocole (incompatible ⇒ `REFUS` + fermeture), enregistre la session, applique les résultats, répond `BIENVENUE` |
| S→A | `BIENVENUE` | `runsMax`, `suspendu`, `battementSecondes` (10) | |
| A→S | `BATTEMENT` | ts, nombre de runs en cours | Met à jour `dernier_contact` (écriture en base à chaque battement, toutes les 10 s : un seuil hors ligne de 30 s l’exige) |
| S→A | `LANCER` | `lancementId` (UUID), runId, script, args, variables (secrets compris, jamais journalisés), `timeoutSeconds` (de `job.timeoutSeconds`) | |
| A→S | `RECU` | lancementId | Accusé de remise |
| A→S | `DEMARRE` | lancementId, pid, ts | Facultatif côté état (le run est déjà RUNNING), enregistre le PID dans `run.output_ref` |
| A→S | `FINI` | lancementId, code, ts, `finSortie` (24 000 car. max), motif éventuel (`REFUSE`, `INTERROMPU`, `DELAI`) | CAS `RUNNING → DONE_OK/DONE_KO` puis `ACQUITTE` |
| S→A | `ACQUITTE` | lancementId | L'agent peut oublier ce résultat |
| S→A | `ARRETER` | lancementId | L'agent tue le groupe de processus (SIGTERM, puis SIGKILL après 10 s) puis envoie `FINI` motif `ARRETE` |
| S→A | `SUSPENSION` | suspendu (bool) | Information (affichage local, journal) ; la décision reste côté serveur |

### 7.1 Remise d'un run (sans double exécution)

1. La réplique connectée choisit un run `PENDING` ciblant cet agent, si l'agent n'est pas suspendu et que ses runs
   `RUNNING` < `runs_max`.
2. Elle génère `lancementId`, l'écrit sur le run et passe le run `PENDING → RUNNING` **par CAS** (`REQUIRES_NEW`).
   CAS perdu ⇒ rien n'est envoyé.
3. Elle envoie `LANCER`. Si l'envoi échoue (connexion tombée), le run reste `RUNNING` avec ce `lancementId` : à la
   reconnexion, `BONJOUR` liste les lancements connus de l'agent ; un `lancementId` **inconnu de l'agent** et sans
   `RECU` (`run.recu_le` NULL, `run.remis_le` > 60 s) est **renvoyé** — au `BONJOUR` et aussi, sur une connexion
   vivante, par la relecture périodique de 5 s — (même `lancementId`, donc sans risque de double exécution grâce au
   journal). Jamais de nouveau `lancementId` pour un run déjà `RUNNING`.
4. La correspondance `lancementId` ↔ (run, tentative) garantit qu'un `FINI` tardif d'une tentative précédente ne
   termine pas la tentative suivante (même idée que le nom de Job K8s unique par lancement).

### 7.2 Coupure et attente indéfinie

- Plus de battement depuis 30 s (ou fermeture de la session) ⇒ agent **hors ligne** ; ses runs `RUNNING` restent
  `RUNNING` **sans limite de temps** (décision du demandeur), signalés « agent injoignable » dans l'UI.
- Le tick **ne passe jamais** un run `AGENT` en échec pour cause de silence. Seuls mettent fin à l'attente : le `FINI`
  de l'agent, l'opérateur (« arrêter », voir §7.3) ou le délai propre au job (`timeoutSeconds`, appliqué **par
  l'agent**).
- « Arrêter » un run d'un agent hors ligne : le run passe `ABORTED` côté serveur tout de suite (comportement opérateur
  actuel) et l'ordre `ARRETER` est **mis en file** (`agent_ordre_en_attente`) pour la reconnexion ; le `FINI` qui
  arrivera ensuite est acquitté sans changer l'état (CAS perdu, normal).
- Alerte (*choix de conception*) : notification `AGENT_HORS_LIGNE` vers le webhook global existant
  (`scheduler.notifications.webhook-url`, `NotificationService`), après 2 min hors ligne si l'agent a des runs
  `RUNNING` ou `PENDING` ; plus la règle Prometheus du §10. Les règles d'alerte par chaîne (`alert_rule`) ne changent pas.

### 7.3 Actions opérateur et relances (décision du demandeur : l'état final est celui que l'agent remonte)

- **« Forcer OK »** : inchangé, refusé sur un run `RUNNING` (seulement `DONE_KO` / `ABORTED`, comme aujourd'hui). On
  attend le résultat de l'agent.
- **« Relancer la production »** (`rerunProduction`), **« Relancer le run »** (`rerunRun`) et **« Reprendre »**
  (`resumeProduction`) : refusés (409, « un script tourne encore sur l'agent <nom> : arrêtez d'abord le run ») tant
  qu'un run `AGENT` concerné est `RUNNING`, que l'agent soit joignable ou non. Aucun second lancement pendant que le
  premier tourne.
- **« Arrêter »** : toujours possible. Agent joignable ⇒ `ARRETER` envoyé ; injoignable ⇒ ordre mis en file
  (`agent_ordre_en_attente`). Le run passe `ABORTED` côté serveur tout de suite (comportement actuel) ; le `FINI` motif
  `ARRETE` qui arrive ensuite est acquitté sans changer l'état.
- **Relances automatiques** (`job.retryCount`, chemin existant de `RunStateService`) selon le motif du `FINI` :

  | Motif | Relance automatique |
  |---|---|
  | code ≠ 0 | oui, comme SHELL |
  | `DELAI` (délai du job dépassé) | oui, comme SHELL |
  | `REFUSE` (hors répertoire autorisé, non exécutable) | non : inutile |
  | `ARRETE` (opérateur) | non (le run est déjà `ABORTED`) |
  | `INTERROMPU` (machine ou agent arrêté pendant le script) | **non** (*choix de conception, délégué par le
  demandeur*) : le script a pu s'arrêter à moitié ; le run reste `DONE_KO` avec le motif, l'opérateur décide |

### 7.4 Horodatages (*choix de conception*)

`startedAt` = `ts` de `DEMARRE`, `endedAt` = `ts` de `FINI`, **corrigés du décalage d'horloge** de l'agent mesuré à
chaque `BONJOUR` et `BATTEMENT` (heure serveur − heure agent, moyenne glissante). Un résultat remonté après une
coupure de plusieurs heures garde ainsi sa vraie durée (durée prévue et `ON_OVERRUN` justes). Sans `DEMARRE` reçu, on
garde l'heure de remise. Il faut pour ça une variante de `RunStateService.markTerminal` qui accepte l'heure de fin.

### 7.5 Connexions à moitié mortes

- Battement agent toutes les 10 s ; ping WebSocket serveur toutes les 20 s ; l'ingress reçoit l'annotation
  `nginx.ingress.kubernetes.io/proxy-read-timeout: "3600"` et `proxy-send-timeout` (sinon coupure à 60 s d'inactivité).
- Côté agent : pas de message du serveur depuis 45 s ⇒ fermeture et reconnexion ; reconnexion avec délai exponentiel
  (1 s → 30 s, avec gigue).
- Une seconde connexion du même agent remplace la première (la plus ancienne est fermée) ; en base, la dernière
  connexion gagne (`replique_connectee`, `session_id`).

## 8. Back (dépôt `spring-boot/APP0000`)

### 8.1 Migration `V13__agents.sql`

```sql
CREATE TABLE agent (
    id                 BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    nom                VARCHAR(64)  NOT NULL UNIQUE,
    description        VARCHAR(255),
    jeton_empreinte    VARCHAR(64)  NOT NULL UNIQUE,  -- SHA-256 hex du jeton, jamais le jeton
    suspendu           BOOLEAN      NOT NULL DEFAULT FALSE,
    runs_max           INT          NOT NULL DEFAULT 10,
    version            VARCHAR(32),
    protocole          INT,
    hote               VARCHAR(255),
    os                 VARCHAR(128),
    java               VARCHAR(64),
    replique_connectee VARCHAR(128),                  -- NULL = hors ligne
    session_id         VARCHAR(64),
    connecte_depuis    TIMESTAMP,
    dernier_contact    TIMESTAMP,
    cree_le            TIMESTAMP    NOT NULL
);
ALTER TABLE job ADD COLUMN agent_id BIGINT REFERENCES agent(id);
CREATE INDEX idx_job_agent ON job(agent_id);
ALTER TABLE run ADD COLUMN lancement_id VARCHAR(36);
CREATE UNIQUE INDEX uq_run_lancement ON run(lancement_id);
-- agent figé sur le run à sa REMISE (PENDING -> RUNNING) : un changement d'agent du job ne déplace pas un run en cours ;
-- un run PENDING suit l'agent actuel de son job
ALTER TABLE run ADD COLUMN agent_id BIGINT REFERENCES agent(id);
CREATE INDEX idx_run_agent_statut ON run(agent_id, status);
ALTER TABLE run ADD COLUMN remis_le TIMESTAMP;     -- envoi du LANCER
ALTER TABLE run ADD COLUMN recu_le  TIMESTAMP;     -- RECU de l'agent
CREATE TABLE agent_ordre_en_attente (
    id           BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    agent_id     BIGINT      NOT NULL REFERENCES agent(id),
    type         VARCHAR(16) NOT NULL,   -- ARRETER
    lancement_id VARCHAR(36) NOT NULL,
    cree_le      TIMESTAMP   NOT NULL
);
CREATE INDEX idx_agent_ordre_agent ON agent_ordre_en_attente(agent_id);
```

(Les noms exacts de colonnes peuvent suivre les conventions du dépôt ; le contenu est fixé.) Suppression d'un agent
référencé par un job : refusée (409), comme les autres objets liés.

### 8.2 Composants

- `JobType.AGENT` ; payload `{"script":"/opt/scripts/x.sh","args":["…"]}` ; le délai est le champ existant
  `job.timeoutSeconds` (défaut 3600, comme les autres types), appliqué **par l'agent** ; l'agent est la
  colonne `job.agent_id` (clé étrangère, pas un nom libre dans le JSON). Validation à l'enregistrement du job : agent
  existant, `script` absolu non vide.
- `AgentExecutor implements RunExecutor` : `dispatch` **ne lance rien** (le run reste `PENDING`, la remise est faite
  par la réplique connectée — voir §5.1 ; le tick ne doit pas compter ce run comme bloqué) ; `abort` met l'ordre
  `ARRETER` en file ou l'envoie ; `sondeParPoll() = false`. `RunScheduler` appelle `dispatch` à chaque passe pour un
  run `PENDING` (ligne « `executor.dispatch(run)` » puis « changement seulement si le statut a bougé ») : pour `AGENT`,
  `dispatch` doit être un simple signal non bloquant au registre (pas de requête par appel).
- **`RunScheduler.reconcileOrphans` doit ignorer `AGENT`** (comme `K8S_JOB` et `SUB_CHAIN`) : sinon un run d'un agent
  hors ligne passerait `DONE_KO` après `timeoutSeconds + 5 min`, ce qui contredit l'attente indéfinie (§7.2).
  *À trancher par l'implémenteur :* si le contrat actuel de `dispatch` impose le passage en `RUNNING`, ajouter une
  méthode `RunExecutor.remiseExterne()` (défaut `false`) que `RunScheduler` consulte pour laisser le run `PENDING`.
- `AgentWebSocketHandler` + `AgentWebSocketConfig` : route `/api/v1/agents/connexion` + `/api/agents/connexion`,
  authentification par jeton (filtre dédié, avant Spring Security, comme `FiltreJetonWebSocket`), messages du §7.
- `AgentRegistry` : sessions locales (agent → session), remise des runs (§7.1), file d'ordres.
- `AgentService` : création (génère le jeton, 32 octets aléatoires en base64url, renvoyé **une seule fois**),
  régénération du jeton (ferme la session en cours), suspension / reprise, suppression, calcul de l'état affiché.
- `AgentController` (`/api/v1/agents`, `/api/agents`) : `GET` liste (avec état calculé), `GET /{id}` (détail + runs
  en cours et récents), `POST`, `PUT /{id}` (description, `runs_max`), `POST /{id}/suspendre`, `POST /{id}/reprendre`,
  `POST /{id}/jeton` (régénère), `DELETE /{id}`. Appels `AppAuth` comme les routes voisines (rôle administrateur quand
  la sécurité est active).
- Audit (`AuditService`) : `CREATE_AGENT`, `UPDATE_AGENT`, `SUSPEND_AGENT`, `RESUME_AGENT`, `REGENERATE_AGENT_TOKEN`,
  `DELETE_AGENT`, cible `agent <nom>`. **Jamais** le jeton ni son empreinte.
- Temps réel : nouvel événement `AGENT_UPDATED` (connexion, déconnexion, suspension, version) sur le canal existant.
- Métriques : `scheduler_agents{etat}` (en_ligne, hors_ligne, suspendu, incompatible, jamais_vu), relue comme
  `MetriquesParallelisme` ; `scheduler_agent_runs_en_cours{agent}`.
- Variables : mêmes règles que SHELL (application < chaîne), plus `APP0000_RUN_ID`, `APP0000_JOB`,
  `APP0000_CHAINE`, `APP0000_DATE_PRODUCTION`. Les secrets partent dans `LANCER` (canal TLS) et sont masqués dans
  `finSortie` par le serveur (`ExecutorSupport.redact`), comme pour SHELL.
- Instantané de chaîne (`chain_version`) : le job `AGENT` y figure avec le **nom** de l'agent, sans jeton.

### 8.3 État affiché d'un agent

| Pastille | Condition |
|---|---|
| ⚪ Jamais vu | `version` NULL (jamais connecté) |
| 🔵 Suspendu | `suspendu` (prioritaire sur les états suivants, avec en plus en ligne/hors ligne en texte) |
| 🔴 Incompatible | connecté mais `protocole` refusé (la session est fermée ; l'état reste visible avec la version reçue) |
| 🔴 Hors ligne | `replique_connectee` NULL ou `dernier_contact` > 30 s |
| 🟠 À surveiller | en ligne et (version < plus haute version vue parmi les agents, ou runs `RUNNING` = `runs_max`) |
| 🟢 En ligne | sinon |

## 9. UI (dépôt `nodejs/APP0000-UI`)

- **Page « Agents »** (menu latéral) : tableau temps réel — pastille, nom, version (⚠ si en retard), Java / OS, hôte,
  dernier contact relatif, runs en cours / max ; compteurs en tête (« 3 en ligne · 1 hors ligne · 1 à mettre à jour »).
  Boutons : « Nouvel agent », « Suspendre / Reprendre ».

  ```
  Agents                                    3 en ligne · 1 hors ligne · 1 à mettre à jour
  ● État        Agent        Version  Java / OS   Dernier contact  Runs
  🟢 En ligne    srv-backup   1.2.0    21 / Linux  il y a 2 s       3 / 10
  🟠 À surveiller srv-legacy  1.1.0 ⚠  21 / Linux  il y a 3 s       1 / 5
  🔴 Hors ligne  srv-nas      1.2.0    21 / Linux  il y a 2 h       2 en attente de retour
  ⚪ Jamais vu   srv-neuf     —        —           —                —
  ```

- **Détail d'un agent** : informations, runs en cours et récents (liens vers la production), régénération du jeton,
  suppression.
- **Création** : nom, description, `runs_max` ⇒ affiche le jeton **une seule fois** avec la ligne de configuration à
  copier et la commande d'installation.
- **Écran de job** : type `AGENT` ⇒ sélecteur d'agent (avec recherche, comme les autres sélecteurs) + chemin du script
  + arguments + délai.
- **Graphe d'exploitation** : un run `AGENT` `RUNNING` dont l'agent est hors ligne porte la mention « agent
  injoignable » ; un run `PENDING` d'un agent suspendu, « agent suspendu ».

## 10. Exploitation et déploiement

- Ingress : section `tls` (certificat mkcert `app0000.homelab.local`) et annotations de délai (§7.5). L'UI et les
  agents utilisent alors `https/wss`.
- Grafana : panneau « Agents » (`scheduler_agents{etat}`) dans `k8s/grafana-dashboard-app0000.yaml` ; règle
  Prometheus `AgentHorsLigne` (agent hors ligne > 5 min).
- Dépôt agent : CI Gitea qui construit le jar et le publie (release Gitea ou Nexus Maven) ; pas d'image Docker.
- RUNBOOK : installer un agent, régénérer un jeton, que faire d'un agent hors ligne avec des runs en attente.

## 11. Tests attendus (minimum)

- Back : remise par CAS (deux remises concurrentes ⇒ un seul `LANCER`) ; `FINI` rejoué ⇒ un seul changement d'état et
  un `ACQUITTE` à chaque fois ; `FINI` d'un ancien `lancementId` ignoré ; coupure pendant `RUNNING` ⇒ le tick ne le
  touche pas, même après des heures (horloge injectable) ; reconnexion avec résultats en attente ⇒ CAS appliqués et
  chaîne qui avance ; agent suspendu ⇒ runs `PENDING` conservés puis remis à la reprise ; `runs_max` respecté ; jeton
  invalide ⇒ 401 ; protocole incompatible ⇒ refus ; jeton absent de l'audit et des réponses (sauf création /
  régénération) ; arrêt d'un run d'agent hors ligne ⇒ ordre mis en file puis envoyé ; relancer / reprendre refusés (409) tant qu'un run
  `AGENT` est `RUNNING` ; `INTERROMPU` sans relance automatique, code ≠ 0 et `DELAI` avec.
- Agent : script hors répertoire autorisé (y compris via lien symbolique) refusé ; même `lancementId` reçu deux fois ⇒
  une seule exécution ; journal rejoué après redémarrage (résultat non acquitté renvoyé, lancement orphelin ⇒
  `INTERROMPU`) ; script qui survit au redémarrage de l'agent réadopté ; délai du job appliqué ; arrêt ⇒ groupe de
  processus tué.
- Bout en bout : agent réel (jar) contre un back de test (`@SpringBootTest` port aléatoire), avec coupure provoquée.

## 12. Livraison proposée

1. Back : modèle + API agents + connexion WebSocket + remise / résultats + `AgentExecutor` (PR back).
2. Agent : dépôt `spring-boot/APP0000-AGENT`, journal, exécution, reconnexion, packaging systemd (PR agent).
3. UI : page Agents, champ agent du job, mentions dans le graphe (PR front).
4. Exploitation : TLS + délais de l'ingress, Grafana, alerte, RUNBOOK.

## 13. Laissé à l'implémenteur

- Noms exacts des classes, découpage en paquets (`com.homelab.app.agent`), format des journaux de l'agent.
- Bibliothèque JSON de l'agent (Jackson par défaut) et outillage de build (Maven, comme le back).
- Fréquence exacte de compactage du journal, emplacement des fichiers de sortie, purge.
