# Supervision des agents : mise à jour, désactivation, désinstallation depuis l'interface

Statut : **à valider** (conception, rien n'est construit). Dépôts concernés : `APP0000` (back), `APP0000-AGENT`, `APP0000-UI`.

## 1. Intention

Aujourd'hui, mettre à jour, arrêter ou retirer un agent demande d'aller sur la machine. Sous Windows, un agent en marche ne peut pas remplacer son propre jar (fichier verrouillé), et un agent planté ne peut pas se réparer lui-même.

On ajoute, sur chaque machine, un **second service, le superviseur**, qui s'occupe de l'agent. Un administrateur pilote tout depuis la page « Agents » : il déclenche la mise à jour d'une ou plusieurs machines, désactive un agent (le service s'arrête vraiment), le réactive, ou le désinstalle, et il voit l'avancement et les échecs. Les deux services sont installés par **un seul installateur** (`.exe` Windows, `installer.sh` Linux).

## 2. Objectifs, non-objectifs, anti-objectifs

**Objectifs**
- Mettre à jour l'agent à la demande d'un administrateur, par agent ou en sélection multiple, avec l'état visible à l'écran.
- Désactiver un agent (service arrêté et non redémarré au boot), puis le réactiver depuis l'interface.
- Désinstaller un agent depuis l'interface.
- Retour arrière automatique si la nouvelle version ne repasse pas en ligne.
- Un seul installateur pour les deux services, un seul jar avec deux modes de lancement.

**Non-objectifs (cette version)**
- Mise à jour automatique sans clic ; déploiement progressif automatisé (l'administrateur choisit lui-même l'ordre).
- Mise à jour du superviseur lui-même et du JRE embarqué : on réexécute l'installateur.
- Première installation à distance (SSH, WinRM) : hors sujet ici. Piste séparée : un bouton « télécharger l'installateur préconfiguré ».
- Signature cryptographique des paquets (voir §6, décision à valider).
- macOS, Windows 32 bits.

**Anti-objectifs (un échec même si « ça marche »)**
- Une mise à jour qui coupe un script en cours ou fait perdre un résultat non acquitté.
- Une machine laissée sans agent fonctionnel après un échec : le retour arrière est obligatoire.
- Le superviseur qui installe un paquet dont l'empreinte SHA-256 ne correspond pas.
- Un jeton, une URL de webhook ou un secret dans l'audit ou les journaux.

## 3. Approches considérées

Question : comment l'ordre arrive-t-il au superviseur ?
- **A. Via l'agent** (message WebSocket relayé en local) : rien de nouveau côté réseau, mais un agent cassé ne peut plus être réparé, ce qui est justement un des buts. Écartée.
- **B. Connexion WebSocket propre au superviseur** : fonctionne même agent arrêté, mais un second protocole à écrire et maintenir. Écartée.
- **C. Le superviseur interroge le serveur** (pull HTTP, même jeton que l'agent). **Choisie par l'administrateur.** Robuste (agent arrêté, reprise après redémarrage), aucune connexion entrante, simple côté serveur ; seul coût : quelques secondes de délai.

## 4. Conception

### 4.1 Sur la machine
- Un jar, deux modes : `agent` (existant) et `superviseur`. Deux services : `App0000Agent` et `App0000Superviseur` (Windows, Procrun, `LocalSystem`) ; `app0000-agent.service` et `app0000-superviseur.service` (Linux). Le superviseur lit le même fichier de jeton que l'agent.
- Le superviseur ne dépend d'aucune autre partie de l'agent et reste petit. Il tourne même si l'agent est arrêté, désactivé ou cassé.
- Jars versionnés côte à côte (`lib/app0000-agent-<v>.jar`), l'agent pointe sur le jar courant (classpath du service sous Windows, lien symbolique sous Linux). L'ancien jar est conservé pour le retour arrière.
- Les scripts en cours survivent déjà à un redémarrage de l'agent (détachés, réadoptés) : une mise à jour ne les coupe pas.

### 4.2 Protocole superviseur ↔ serveur (HTTP, authentifié par `Authorization: Bearer <jeton>`, comme la poignée de main WebSocket ; hors OIDC dans `SecurityConfig`)
- `GET /api/v1/agents/supervision/ordre` : renvoie `{ordreId, etat, versionCible, paquet:{version, sha256, taille, javaMinimum}, actif, desinstaller, agentEnLigne, versionAgentEnLigne}`. Appelé toutes les **30 s** (appel de ma part, voir §7).
- `GET /api/v1/agents/supervision/paquets/{version}` : télécharge le jar.
- `POST /api/v1/agents/supervision/rapport` : `{ordreId, etape, message, versionInstallee, serviceActif}`.
- Double mapping `/api/v1` et `/api` comme les autres contrôleurs.

### 4.3 État côté serveur (migration `V<n>__supervision_agents.sql`, prochaine libre ; compatible H2 et PostgreSQL)
- Sur `agent` : `version_cible`, `actif_souhaite` (défaut vrai), `desinstallation_demandee`, `maj_etat`, `maj_message`, `maj_ordre_id`, `maj_modifie_le`, `superviseur_version`, `superviseur_dernier_contact`.
- Table `agent_paquet` : `version` (unique), `sha256`, `taille`, `contenu` (octets, stockés en base : le jar fait quelques Mo), `cree_par`, `cree_le`.
- Les colonnes sont écrites par `UPDATE` ciblés dans `AgentService` (règle de verrous existante : ligne `chain` → ligne `agent` → lignes `run`). Aucun envoi temps réel dans une transaction : `AGENT_UPDATED` après commit.

### 4.4 États de la mise à jour
`DEMANDEE` → `TELECHARGEMENT` → `INSTALLATION` → `VERIFICATION` → `REUSSIE` ; ou `ECHEC` (le motif est affiché, le retour arrière est déjà fait). Ordre annulable tant que `DEMANDEE`.
- Le superviseur télécharge, vérifie le SHA-256, arrête l'agent, bascule le jar, relance, puis **attend que le serveur voie l'agent en ligne avec la version cible** (délai 120 s, voir §7). Sinon : remet l'ancien jar, relance, rapporte `ECHEC`.
- Le serveur passe à `REUSSIE` seulement quand l'agent se reconnecte avec la version attendue (`BONJOUR.version`).

### 4.5 Désactiver / réactiver
- Distinct de la **suspension** existante (agent connecté qui n'accepte plus de nouveaux runs). « Désactiver » : le superviseur arrête le service agent **et** le met en démarrage désactivé (reste arrêté après un redémarrage de la machine). Le superviseur, lui, continue de tourner : « Activer » est donc possible depuis l'interface.
- Refusé si l'agent a des runs actifs, sauf confirmation « forcer » explicite. Les runs `AGENT` vers un agent hors ligne restent `PENDING` (attente indéfinie, comportement existant).

### 4.6 Désinstaller
- Refusé si l'agent a des runs actifs, sauf « forcer ». Confirmation à l'écran en saisissant le nom de l'agent. Option « supprimer aussi les données » (journal, configuration).
- Le superviseur arrête l'agent, rapporte l'étape finale, puis lance le désinstalleur silencieux détaché (Windows : `Uninstall.exe /S` ; Linux : script de désinstallation) qui retire les **deux** services, y compris le superviseur.
- Irréversible depuis l'interface : plus personne n'écoute sur la machine. L'état `DESINSTALLE` est posé quand le superviseur a rapporté l'étape finale. La fiche de l'agent et son historique de runs sont **conservés** ; la suppression de la fiche reste l'action existante (`DELETE /agents/{id}`). Pour réinstaller, il faut un nouvel installateur et un nouveau jeton.

### 4.7 Interface (`APP0000-UI`, page « Agents »)
- Colonnes : version courante, badge « mise à jour disponible » si une version plus récente existe, état de la mise à jour avec le message d'échec, état du service (actif, désactivé).
- Actions : « Mettre à jour » (ligne ou sélection multiple, choix de la version), « Désactiver » / « Activer », « Désinstaller » (confirmation).
- Section « Versions de l'agent » : dépôt d'un paquet (jar), liste des versions et empreintes.
- Mise à jour en temps réel par les événements `AGENT_UPDATED` existants. Respect des droits : l'interface masque ce qui est refusé.

### 4.8 Droits et audit
- Mise à jour, désactiver, activer : `GLOBAL:AGENT:WRITE`. Déposer un paquet et désinstaller : `GLOBAL:ADMINISTRATION:WRITE` (un paquet est du code qui s'exécutera en `LocalSystem` sur toutes les machines).
- Audit : `UPDATE_AGENT_VERSION`, `DISABLE_AGENT`, `ENABLE_AGENT`, `UNINSTALL_AGENT`, `UPLOAD_AGENT_PACKAGE`, avec l'opérateur et la version, jamais de jeton.

### 4.9 Installateurs
- L'installateur Windows installe et configure les deux services, protège le dossier de données comme aujourd'hui, et le désinstalleur retire les deux. `installer.sh` installe les deux unités systemd.
- Les machines déjà installées (installateur 1.x, un seul service) passent à la nouvelle version en réexécutant le nouvel installateur, une fois.

## 5. Découpage de la réalisation
1. **Back** : migration, entités et API de supervision (agent) et d'administration, paquets, droits, audit, temps réel, tests.
2. **Agent** : mode superviseur (poll, téléchargement, vérification, bascule, retour arrière, désactivation, désinstallation), gestion des services Windows et Linux, installateurs, tests contre un faux serveur.
3. **UI** : page Agents.
4. **Documentation** : runbook, README, CLAUDE.md.
Ordre : back d'abord (contrat), puis agent et UI en parallèle.

## 6. Décisions à valider
- **Signature des paquets.** Version 1 proposée : le serveur APP0000 est la racine de confiance (SHA-256 fourni par le serveur, dépôt réservé à `ADMINISTRATION:WRITE`, audit). Limite : un serveur compromis pourrait pousser du code en `LocalSystem` sur toutes les machines, ce qui dépasse ce que permettent aujourd'hui les scripts (limités aux dossiers autorisés). Une signature Ed25519 des paquets, clé publique embarquée dans l'installateur, supprimerait ce risque : recommandée en phase 2.
- **Droit pour désinstaller** : `ADMINISTRATION:WRITE` plutôt que `AGENT:WRITE` (ma proposition).

## 7. Appels de ma part (à corriger si besoin)
Intervalle d'interrogation 30 s ; délai de vérification après mise à jour 120 s ; paquets stockés en base ; taille maximale d'un paquet 64 Mio ; conservation des 5 dernières versions installables côté machine ; un seul ordre actif par agent (une nouvelle demande remplace une demande non commencée).

## 8. Laissé au réalisateur
Noms exacts des colonnes et des champs JSON ; mécanisme précis de bascule du jar selon l'OS ; détails de l'écran ; choix de la politique de nouvelle tentative réseau du superviseur ; tests (un faux serveur pour l'agent, `@EnabledOnOs` pour Windows). Vérification réelle sous Windows : recette manuelle sur votre machine, comme pour l'installateur.

## 9. Précisions issues de la relecture (mes appels, à corriger si besoin)

**Contrat d'ordre (§4.2).** L'ordre est un **état souhaité persistant**, réconcilié par le superviseur à chaque interrogation, pas une commande ponctuelle : `versionCible`, `actif`, `desinstaller`. Chaque changement incrémente `ordreId`, qui sert seulement à relier les rapports à la demande. Règles :
- Une mise à jour en cours (`DEMANDEE` à `VERIFICATION`) : « Désactiver », « Désinstaller » et « Activer » sont refusés (409) jusqu'à `REUSSIE` ou `ECHEC`. Une nouvelle mise à jour remplace une demande seulement si elle n'a pas commencé, et est refusée (409) sur un agent désactivé (réactiver d'abord).
- **Lecture de `etat` par le superviseur.** L'ordre porte `etat` (le `majEtat` de l'agent). Le superviseur n'agit sur une nouvelle mise à jour que si `etat = DEMANDEE`, ou s'il reprend l'`ordreId` qu'il a lui-même journalisé. `ECHEC`, `REUSSIE` et `AUCUNE` signifient « rien à faire » : `versionCible` reste renseignée après `ECHEC`/`REUSSIE` et ne doit pas déclencher une nouvelle exécution.
- **Échappatoire d'une mise à jour bloquée** (superviseur mort en cours de route) : `POST /agents/{id}/mise-a-jour/abandonner` (`AGENT:WRITE`), seulement si l'état est `TELECHARGEMENT`/`INSTALLATION`/`VERIFICATION` et que le superviseur est absent ou que le dernier rapport (`majModifieLe`) date de plus de 15 minutes (sinon 409). Effet : `ECHEC`, message « abandonnée par <opérateur> », nouvel `ordreId`, `versionCible` conservée. Pas d'expiration automatique côté tick (à venir).
- Une action admin qui ne change rien (désactiver un agent déjà désactivé, activer un agent déjà actif, redemander la même désinstallation) renvoie l'état courant sans incrémenter `ordreId` ni auditer ; redemander la désinstallation avec une autre option `supprimerDonnees` est refusé (409).
- « Activer » annule une désactivation ou une désinstallation demandée tant que le superviseur n'a pas rapporté l'étape `DESINSTALLATION` ; c'est une **retraite** : elle ne demande pas de superviseur présent. Ensuite (`desinstalle` vrai) c'est irréversible, et l'ordre de l'agent est inerte (`actif=false`, `desinstaller=false`, pas de version ni de paquet, `etat=AUCUNE`) jusqu'à la régénération du jeton, qui réinitialise l'état de supervision (réinstallation).
- Le superviseur tient un **journal local** (fichier) de l'étape en cours. Après un plantage ou un redémarrage, il reprend de façon idempotente à partir de ce journal et de l'état souhaité renvoyé par le serveur.

**Version (§4.4).** La version d'un paquet est **lue du manifeste du jar** (`Implementation-Version`) à l'envoi, jamais saisie : elle est donc forcément celle que l'agent annonce dans `BONJOUR`. Ordre = comparaison numérique de type semver (le badge « mise à jour disponible » compare à la plus haute). Réinstaller une version identique ou revenir à une plus ancienne est permis par une action explicite « Remettre cette version ». Une version déjà présente avec une empreinte différente est refusée (409) : un jar corrigé exige une nouvelle version. Le calcul « agent en retard » existant (`EtatAgent`) est aligné sur la même comparaison.

**Authentification (§4.2).** Les routes `/api/**/agents/supervision/**` ont leur propre filtre dans `SecurityConfig`, hors OIDC et hors CSRF, qui retrouve l'agent par l'empreinte du jeton (sans session WebSocket). Sur un 401 (jeton régénéré ou agent supprimé), le superviseur continue d'interroger avec un délai croissant, sans rien désinstaller ni modifier ; la correction est manuelle. Seuls les changements d'état sont audités, pas chaque interrogation.

**Vérification et panne réseau (§4.4).** Succès = preuve locale (service démarré et stable 30 s) **et** confirmation du serveur (agent en ligne avec la version cible dans les 120 s). Si le serveur est injoignable pendant la fenêtre, le superviseur ne revient pas en arrière : il reste en `VERIFICATION` jusqu'à 10 minutes. Retour arrière seulement si le service plante ou si le serveur répond et que l'agent n'est pas en ligne. Les rapports sont mis en file et renvoyés. Avant de lancer le désinstalleur, il retente le dernier rapport pendant 60 s puis continue quand même (la désinstallation est voulue) ; le serveur affichera alors l'agent hors ligne puis `DESINSTALLE` si le rapport est passé.

**Machines sans superviseur.** Pas de contact du superviseur depuis plus de 2 minutes, ou jamais : état « superviseur absent » à l'écran. L'API refuse les ordres (409) pour ces agents ; la sélection multiple les saute et les liste. Aucune file d'attente silencieuse.

**Runs actifs (§4.5, §4.6).** Sont « actifs » les runs remis à l'agent et non terminés (`RUNNING`, ou remis et pas encore finis). Les `PENDING` non remis ne comptent pas. Pour éviter la course entre la vérification et une remise : à la création de l'ordre de désactivation ou de désinstallation, le serveur **pose d'abord la suspension** de l'agent (plus de nouvelle remise), sous le verrou de la ligne agent, **puis** vérifie les runs actifs ; s'il y en a et que « forcer » n'est pas demandé, il lève la suspension et refuse. Après désactivation ou désinstallation, les runs `AGENT` ciblant l'agent restent `PENDING` (attente indéfinie, comportement existant).

**Paquet (§4.3).** Jar « fat » unique (shade, déjà le cas). Le manifeste porte `Java-Minimum` ; le superviseur refuse le paquet **avant toute modification** si le JRE embarqué est plus ancien (`ECHEC`, rien n'a changé). Les octets sont dans une table séparée, jamais chargés avec l'entité agent, et écrits en flux côté Java. Le pilote PostgreSQL met cependant une valeur `bytea` entièrement en mémoire à la lecture : N téléchargements simultanés occupent N fois la taille du jar en tas. Accepté pour une petite flotte (plafond 64 Mio par paquet) ; des lignes par morceaux ou des Large Objects sont un travail futur.

## 10. Addendum : mises à jour croisées (l'agent met à jour le superviseur)

Décision de l'administrateur (remplace le non-objectif « le superviseur ne se met pas à jour » du §2) : le superviseur met à jour l'agent **et** l'agent met à jour le superviseur. Pour l'utilisateur ce sont deux actions simples, « Mettre à jour l'agent » et « Mettre à jour le superviseur », chacune avec sa version, son état et ses boutons (abandonner, annuler). Les mécanismes restent invisibles.

- **Deux cibles indépendantes en données, jamais mises à jour en même temps** : une demande sur une cible est refusée (409) tant que l'autre est en `DEMANDEE`, `TELECHARGEMENT`, `INSTALLATION` ou `VERIFICATION` (annuler la demande `DEMANDEE` lève le blocage). Désactiver, désinstaller et activer sont refusés (409) pendant une mise à jour du superviseur `DEMANDEE`..`VERIFICATION` ; une demande `SUPERVISEUR` est refusée si la désinstallation est demandée ou l'agent désactivé ; la réinstallation (jeton régénéré) réinitialise aussi cette cible.
- **Deux cibles par machine** : `AGENT` (conception des §4 et §9, inchangée) et `SUPERVISEUR`. Même jar, même table de paquets (§4.3), mais deux versions voulues, deux états (`MajEtat`), deux numéros d'ordre. Les deux services peuvent tourner sur des versions différentes du jar, chacun depuis son jar versionné.
- **Trajet de l'ordre `SUPERVISEUR`** : par la connexion WebSocket **de l'agent** (déjà authentifiée, aucun nouveau canal). Le serveur envoie `MAJ_SUPERVISEUR` après commit ; l'agent télécharge le paquet en HTTP (même route et même jeton que le superviseur), vérifie l'empreinte et le Java minimum, arrête le service superviseur, bascule son jar, le relance, vérifie localement (service stable 30 s) puis rapporte.
- **Messages** (additifs, protocole inchangé) : serveur vers agent `{"type":"MAJ_SUPERVISEUR","ordreId":12,"version":"1.4.0","sha256":"<hex>","taille":123456,"javaMinimum":21}` ; agent vers serveur `{"type":"RAPPORT_MAJ_SUPERVISEUR","ordreId":12,"etape":"TELECHARGEMENT|INSTALLATION|VERIFICATION|ECHEC","message":"…","versionInstallee":"1.3.0"}`. `BONJOUR` gagne le champ facultatif `"capacites":["MAJ_SUPERVISEUR"]`.
- **Compatibilité** : un type de message inconnu est rejeté par un ancien agent, alors qu'un champ inconnu est ignoré. Le serveur n'envoie donc `MAJ_SUPERVISEUR` **qu'aux agents qui annoncent la capacité** ; sinon la demande est refusée (409, « mettre d'abord l'agent à jour »). Un ancien agent peut ainsi toujours être mis à jour par son superviseur.
- **Réussite** : le serveur passe à `REUSSIE` quand l'interrogation du superviseur annonce `version == versionCible du superviseur` (état `INSTALLATION` ou `VERIFICATION`). Le verdict local de l'agent gagne, comme pour l'autre cible : `ECHEC` du même ordre accepté même après `REUSSIE`.
- **Règles de l'autre cible reprises à l'identique** : état souhaité persistant et `ordreId` ; mise à jour en cours = une demande de plus refusée (409) ; remplacement d'une demande seulement en `DEMANDEE` ; annuler seulement en `DEMANDEE` ; **abandonner** si l'agent est hors ligne ou sans nouvelle depuis 15 minutes ; une action sans effet ne change pas l'ordre ni l'audit.
- **Conditions pour demander** : agent en ligne et capable ; version connue. Le renvoi de l'ordre en cours se fait à la reconnexion de l'agent (`BIENVENUE`).
- **Droits et audit** : `AGENT:WRITE` ; actions d'audit `UPDATE_SUPERVISOR_VERSION`, jamais de jeton.
- **Si les deux services sont morts en même temps**, aucun ne peut réparer l'autre : réinstallation (installateur ou déploiement SSH).
- **Paquets Linux** : un `.deb` (Ubuntu 24.04, Debian 13) qui dépend du paquet Java 21 du système ; Windows garde le JRE embarqué.
