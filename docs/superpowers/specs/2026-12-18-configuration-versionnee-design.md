# Configuration versionnée en base, avec activation programmée

Date : 2026-12-18. Statut : proposition, en attente d'approbation. Aucun code n'est écrit.

## 1. Intention

Aujourd'hui, la configuration de Guetteur est un répertoire de fichiers `.cfg` lu au démarrage et relu à chaud par
`RESTART_PROGRAM`. Elle arrive par Git, la CI et un ConfigMap Kubernetes. Il n'y a ni historique de ce qui a été actif,
ni moyen de programmer une mise en production de supervisions à une date donnée, ni retour arrière simple.

Le besoin vient des mises en production d'infrastructure. Une application de l'entreprise transforme un fichier Excel en
fichiers `.cfg` (commandes NRPE, hôtes, services). Il faut pouvoir publier ces fichiers à l'avance, dire « à activer le
01/01/2027 à 00:00 », et revenir à une version antérieure si la mise en production se passe mal.

## 2. Objectifs, non-objectifs, anti-objectifs

Objectifs :
- Enregistrer en base chaque version de chaque fichier de configuration, sous forme découpée en objets, avec une
  empreinte du texte normalisé.
- Détecter les nouveaux fichiers et les modifications par une scrutation régulière (toutes les minutes).
- Programmer l'activation d'une publication à une date et une heure, par un appel HTTP de l'application qui produit les
  fichiers.
- Revenir à un état antérieur d'une application, immédiatement ou à une date.
- Appliquer le changement à chaud sur toutes les instances, au même moment, sans les redémarrer.

Non-objectifs :
- Pas d'interface d'édition de la configuration : les fichiers restent écrits par les applications et par les équipes.
- Pas de notification S3 ni de surveillance de système de fichiers : la scrutation est le seul mécanisme de détection.
- Pas de purge des anciennes versions dans cette première version.

Anti-objectifs (ce qui rendrait la fonction mauvaise même si elle marche) :
- Une configuration invalide ou incomplète ne doit jamais devenir active. L'ancienne continue de tourner.
- Une panne du NAS, de la base ou de Redis ne doit jamais supprimer de supervision.
- Deux instances ne doivent jamais travailler avec deux configurations différentes, même quelques secondes.

## 3. Ce que le code fait aujourd'hui (constats)

- `ChargeurConfiguration.charger(Path racine)` parcourt un répertoire, lit tous les `.cfg` triés par chemin et construit
  une `Configuration`. Il refuse une directive inconnue en nommant le fichier et la ligne. Il résout l'héritage `use` sur
  l'ensemble des fichiers lus. Il comprend aussi des lignes qui ne sont pas des `define`, comme `$USER1$ = valeur`.
- `Verification.executer(répertoire, total, dynamique)` valide un répertoire sans lancer Guetteur.
- `ConfigurationGuetteur.recharger` est le rechargement à chaud : il valide, charge, puis applique soit par le
  répartiteur (mode dynamique), soit par `Partage.restreindre` (mode statique), soit directement. Une configuration
  refusée laisse tourner l'ancienne. Une application qui échoue en route redémarre le processus (code 75).
- Chaque instance charge la configuration complète, puis ne garde que ses hôtes.
- Il n'y a aucun serveur HTTP : le `pom.xml` n'a que `spring-boot-starter`. Les ports existants (Livestatus, workers) sont
  des serveurs de sockets propres au projet.
- Les migrations PostgreSQL sont dans `src/main/resources/db/migration` (V1 à V3).
- Un verrou Redis sert déjà à élire le chef de la répartition dynamique.

## 4. Approches envisagées

1. **Tout dans Guetteur** (choisie). Un petit serveur HTTP, un scrutateur, de nouvelles tables PostgreSQL, et le
   rechargement à chaud existant pour l'application. Un seul processus et un seul déploiement. Le moteur expose un port
   d'administration et porte l'accès au NAS.
2. **Un service de configuration séparé.** Il fait la scrutation, la validation, la base et le HTTP ; Guetteur ne lit que le
   lot actif. Les accès et l'exposition HTTP sortent du moteur, au prix d'un composant de plus à déployer, contraire au
   choix d'un seul processus.
3. **Historique seul**, sans programmation ni endpoint. Le plus petit travail, mais il ne répond pas au besoin de
   programmer une mise en production.

Choix de l'utilisateur : l'approche 1, avec les fichiers sur un NAS monté en système de fichiers.

## 5. Conception décidée par l'utilisateur

- Chaque dossier de premier niveau de la racine de configuration est une **application** ; son nom est l'identifiant de
  l'application. Il contient ses hôtes, ses services et ses commandes.
- Une version d'un fichier est enregistrée en base sous forme **découpée** (objets et directives), avec une empreinte du
  texte **normalisé** (espaces, sauts de ligne). Si l'empreinte change, une nouvelle version est créée.
- La scrutation passe **toutes les minutes** et est obligatoire pour toutes les applications.
- Le **comportement par défaut sans appel** : un changement détecté est programmé tout de suite (activation immédiate).
- Le comportement **avec appel** (option B retenue) : l'application appelle Guetteur **avant** de déposer ses fichiers,
  pour annoncer la publication à venir et sa date d'activation. La scrutation rattache ensuite les fichiers déposés à
  l'annonce.
- L'appel est un **endpoint HTTP**.
- Les retours arrière sont possibles vers n'importe quelle version antérieure.
- Pour deux publications qui se suivent : le lot le plus récent **remplace** les lots encore programmés dont la date est
  égale ou postérieure à la sienne. Les lots programmés à une date antérieure restent. Cette règle suppose que chaque
  publication contient tous les fichiers de l'application, ce que l'utilisateur a confirmé.
- Le chiffrement des secrets en base est **reporté à plus tard** par l'utilisateur.
- Il n'y a pas de contacts communs à toutes les applications.

## 6. Conception proposée (mes choix, à corriger)

### 6.1 Vocabulaire

- **Version de fichier** : le contenu découpé d'un fichier à un instant, identifié par (application, chemin, empreinte).
- **Lot** : l'état complet d'une application à un instant, c'est-à-dire la liste de ses fichiers, chacun avec la version
  retenue. Un lot a une date d'activation et un statut.
- **Ensemble actif** : l'union des lots actifs de toutes les applications. C'est la configuration que les instances chargent.

### 6.2 Tables PostgreSQL (migration V5)

- `config_fichier_version` : identifiant, application, chemin, empreinte, contenu découpé (JSON), date de détection.
  Unicité sur (application, chemin, empreinte).
- `config_lot` : identifiant, application, date d'activation (UTC), statut, origine (annonce ou scrutation), date de
  création, raison du refus ou de l'échec.
- `config_lot_fichier` : lot, chemin, version de fichier (vide si le fichier est absent dans ce lot).
- `config_annonce` : identifiant, application, date d'activation demandée, date d'expiration, lot rattaché, statut.
- `config_actif` : une ligne par changement d'ensemble actif, avec un numéro croissant, la date et la liste des lots.
  La dernière ligne est la référence que suivent les instances.

Statuts d'un lot : EN_ATTENTE_DE_FICHIERS (annonce reçue), PROGRAMME, ACTIF, REMPLACE, REFUSE (validation échouée),
ECHEC (échec à l'activation), EXPIRE (annonce sans fichiers), ANNULE.

### 6.3 Scrutation

- Une seule instance scrute à la fois, élue par un verrou Redis, comme le chef de la répartition. Sans Redis, personne ne
  scrute : la configuration en place reste active.
- Chaque minute, pour chaque application, on lit les fichiers `.cfg`, on les normalise et on calcule l'empreinte.
- Un fichier n'est retenu que s'il a la **même empreinte à deux scans de suite**. Cela évite de lire une copie à moitié écrite
  et tient lieu de signal de fin de dépôt.
- Une empreinte nouvelle crée une version de fichier. Les contenus déjà connus ne sont pas recréés.
- Normalisation : fins de ligne unifiées, espaces de fin de ligne retirés, lignes vides en trop retirées. Un commentaire
  modifié crée une version : c'est inoffensif et évite de décider de ce qui est significatif.
- Une racine illisible, un NAS non monté ou un dossier d'application vide est une **erreur journalisée**, jamais une
  suppression. Un fichier n'est déclaré absent que si le reste du dossier de l'application est lisible.

### 6.4 Annonce et lot

1. L'application appelle `POST` sur l'endpoint d'annonce avec son identifiant d'application et une date d'activation
   (avec fuseau). Guetteur crée une annonce valable une heure par défaut (réglable).
2. Elle dépose ses fichiers. Quand la scrutation voit un état stable de l'application, elle crée un lot rattaché à l'annonce,
   avec cette date.
3. Sans annonce valide pour l'application, le lot est créé avec une activation immédiate.
4. Le lot est validé (voir 6.5). S'il est refusé, il est enregistré avec la raison et n'est jamais activé.
5. Une annonce sans fichier à son expiration passe EXPIRE. Un appel pour une date déjà passée est refusé.
6. Les appels d'une même application sont traités l'un après l'autre.

Règle de remplacement : un nouveau lot de l'application remplace ses lots PROGRAMME dont la date d'activation est
supérieure ou égale à la sienne. Les lots remplacés restent dans l'historique. Un retour arrière est un nouveau lot qui
reprend les versions d'un lot antérieur, avec la date voulue (par défaut maintenant).

### 6.5 Validation et activation

- La validation est la même que `Verification.executer` : on écrit l'ensemble candidat dans un répertoire temporaire, avec les
  fichiers regénérés depuis le contenu découpé, et on le fait relire par le chargeur existant. La validation porte sur
  **l'ensemble** (toutes les applications), car une application peut référencer des objets d'une autre.
- Au moment d'une date d'activation, l'instance élue (le chef) recalcule l'ensemble candidat, le **revalide** car l'état des
  autres applications a pu changer, puis écrit une nouvelle ligne dans `config_actif`. Si la validation échoue, le lot passe
  ECHEC, l'événement est journalisé, et l'ensemble actif ne change pas.
- Chaque instance relit `config_actif` toutes les quelques secondes. Quand le numéro change, elle régénère le répertoire local
  de l'ensemble actif (de façon déterministe), puis appelle le chemin de rechargement existant (`recharger`). Toutes les
  instances suivent donc la même ligne ; aucune ne décide seule de la date.
- Au démarrage, une instance charge l'ensemble de la dernière ligne de `config_actif`. Si la base est vide, elle importe
  d'abord ce qu'elle trouve, avec une activation immédiate.

### 6.6 Endpoint HTTP

- Serveur HTTP minimal du JDK, sans Spring web, sur un port dédié distinct de Livestatus et des workers.
- Authentification par jeton, un jeton par application (le jeton ne vaut que pour son dossier). TLS obligatoire hors de la
  boucle locale, comme pour les workers. Sans jeton valide, aucune route ne répond.
- Routes prévues : annoncer une publication, lister les lots d'une application et leur statut, annuler un lot programmé,
  programmer un retour arrière vers un lot antérieur.

### 6.7 Compatibilité

Fonction désactivée par défaut. Désactivée, Guetteur lit `guetteur.configuration` comme aujourd'hui, sans rien changer. Activée,
la racine du NAS remplace ce répertoire comme source, et chaque pod garde un répertoire local temporaire pour l'ensemble actif.

## 7. Sécurité et risques

- Les fichiers peuvent contenir des secrets (macros `$USERn$` avec mots de passe ou communautés SNMP). Les enregistrer en
  base élargit leur exposition. L'utilisateur a reporté la décision : la première version les stocke tels quels, et le
  chiffrement viendra plus tard. Ce point doit être rappelé avant toute mise en production.
- L'endpoint d'annonce peut modifier la supervision de toute l'entreprise : jeton par application, TLS, journal de chaque appel.
- Un correctif déposé sans annonce remplace les lots programmés de l'application (règle de remplacement) : un correctif à la
  main peut annuler une mise en production prévue. Chaque remplacement est journalisé avec le lot remplacé.
- Les instances restent sur l'ancienne configuration en cas de panne de la base ou de Redis.

## 8. Ce qui est laissé au constructeur

Noms exacts des propriétés et des tables, format JSON du contenu découpé, choix de la bibliothèque de sérialisation, forme
précise des routes et des codes d'erreur, cadence de relecture de `config_actif` (quelques secondes), organisation des classes
dans un nouveau paquet, et plan de tests. Les tests doivent couvrir : deux publications qui se suivent, une date passée, une
annonce expirée, un fichier à moitié écrit, un NAS illisible, une validation qui échoue à l'activation, un retour arrière, et
deux instances qui suivent la même ligne `config_actif`.

## 9. Questions ouvertes

Questions closes : chaque publication contient tous les fichiers de l'application (règle de remplacement du paragraphe 6.4
confirmée) ; le chiffrement des secrets est reporté.

Reste à vérifier, par l'utilisateur, avant la mise en production : les hôtes et services d'une application utilisent-ils des
objets définis ailleurs que dans son dossier ? Cela concerne les commandes (par exemple une commande de ping ou
`check_host_alive` définie une fois pour tous), les modèles (`use generic-service`, `register 0`) et les périodes horaires
autres que `24x7`, qui est intégrée. Le test est simple : lancer `--verifier` sur le dossier d'une seule application. S'il
passe, rien n'est commun. S'il est refusé en nommant une commande ou un modèle inconnu, cet objet doit être mis dans chaque
dossier d'application, ou dans un dossier réservé `commun`. Le dossier `commun` est donc **accepté mais facultatif** : s'il
existe, il est traité comme une application, sans annonce obligatoire.

## 10. Écarts constatés à l'implémentation

Ce que le code fait différemment de ce document, décidé pendant la construction :

- **Migration V5** et non V4 : `V4__replica.sql` existait déjà.
- **Table `config_observation`** (application, empreinte du dernier état vu sur le NAS, date) en plus des tables prévues. Sans
  elle, la scrutation comparerait le NAS à l'ensemble actif et défairait un retour arrière au passage suivant.
- **Statuts d'un lot** : `PROGRAMME`, `ACTIF`, `REMPLACE`, `REFUSE`, `ECHEC`, `ANNULE`. L'attente de fichiers et l'expiration sont
  des statuts de l'**annonce** (`OUVERTE`, `RATTACHEE`, `EXPIREE`). Un lot actif remplacé par un lot activé plus récent passe
  `REMPLACE`.
- **Origine d'un lot** : `ANNONCE`, `SCRUTATION` ou `RETOUR` (retour arrière).
- **Dates** en secondes epoch UTC (`bigint`), comme `notification.cree_le`.
- **Validation en plusieurs tours** (scrutation et activation) : une application qui s'appuie sur une autre déposée en même
  temps (modèles communs) est acceptée au tour suivant, quel que soit l'ordre des dossiers.
- **Un retour arrière** marque aussi `REMPLACE` les lots programmés d'activation égale ou postérieure, pour qu'ils ne le défassent
  pas.
