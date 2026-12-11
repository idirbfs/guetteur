# Partage de charge entre deux Guetteur : plan d'implémentation

> **Pour les exécutants :** sous-skill requis : superpowers:subagent-driven-development (recommandé) ou superpowers:executing-plans. Les étapes se cochent (`- [ ]`).

**Objectif :** deux pods Guetteur se partagent les hôtes (étiquette `_REPLICA`, sinon hash du nom), Thruk affiche les deux moitiés.

**Architecture :** une fonction pure `Partage.restreindre` réduit la `Configuration` chargée à l'indice du pod ; la clé Redis est suffixée par l'indice ; `guetteur` devient un StatefulSet à 2 réplicas, chacun avec son Thruk voisin sur `127.0.0.1`, et un Thruk frontal les agrège par des backends `http`.

**Pile :** Java 25, Spring Boot 4.2, JUnit 5, Maven (JDK 25 : `~/.local/jdk25dl/jdk-25.0.5.1+2`), kustomize, Thruk.

**Conception :** `docs/superpowers/specs/2026-12-11-partage-de-charge-design.md`

## Contraintes globales

- Livestatus reste lié à `127.0.0.1` ; ne jamais l'exposer (Flannel n'applique pas les NetworkPolicy).
- Code, commentaires, messages et commits en français ; TDD ; commits terminés par `Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>`.
- `guetteur.partage.total` à 1 (défaut) : comportement strictement inchangé, clé Redis comprise.
- Tests : `export JAVA_HOME=$HOME/.local/jdk25dl/jdk-25.0.5.1+2 PATH=$JAVA_HOME/bin:$PATH; mvn -q -o test`.
- Aucun mot de passe ni clé dans Git ; le Secret `guetteur-secrets` se crée par `scripts/secrets-k8s.sh`.
- Ne jamais lancer `kubectl delete` dans `app0000` ni `app0000-ui`, ni `kubectl apply` dans `argocd` ou `gitea-runner`.

## Points de vigilance (non couverts par les tâches suivantes)

- Un hôte étiqueté `_REPLICA` à une valeur non entière (« a ») : refus avec le nom de l'hôte. Test dans la tâche 1.
- Un parent d'hôte de l'autre moitié : refus (pas de perte silencieuse). Test dans la tâche 1.
- Un groupe d'hôtes dont tous les membres sont de l'autre moitié : reste défini, vide. Test dans la tâche 1.
- `guetteur.partage.indice` à `auto` sur un nom de pod sans ordinal (`guetteur-abc`) : arrêt avec message. Test dans la tâche 1.
- Un service qui porte `_REPLICA` : refus (« poser _REPLICA sur l'hôte »). Test dans la tâche 1.

## Structure des fichiers

- Créer `src/main/java/com/homelab/guetteur/config/Partage.java` : propriétaire, validation, réduction, indice, clé Redis.
- Modifier `GuetteurProperties.java` (enregistrement `Partage`), `ConfigurationGuetteur.java` (bean `Donnees`, clé Redis), `Verification.java`, `GuetteurApplication.java` (argument), `application.properties`.
- Créer les tests `PartageTest`, `PartageEtatsTest` (deux instances).
- Kubernetes : remplacer `k8s/deployment.yaml` par `k8s/statefulset.yaml`, créer `k8s/thruk-frontal.yaml` et `thruk/frontal.conf`, modifier `k8s/thruk.yaml`, `k8s/ingress.yaml`, `k8s/kustomization.yaml`, `scripts/secrets-k8s.sh`, `.gitea/workflows/deploy.yaml`.

### Tâche 1 : `Partage` (réduction de la configuration)

**Fichiers :** créer `src/main/java/com/homelab/guetteur/config/Partage.java` et `src/test/java/com/homelab/guetteur/config/PartageTest.java`.

**Interfaces :**
- Produit : `public final class Partage` avec
  - `static int proprietaire(Configuration.Supervise hote, int total)` : variable `REPLICA` des options (clé en majuscules, déjà ainsi dans `Options.variables()`) si présente, sinon `Math.floorMod(hote.hote().toLowerCase(Locale.ROOT).hashCode(), total)`. Valeur non entière ou hors de `0..total-1` : `ErreurConfiguration("hôte X : _REPLICA doit être un entier de 0 à N-1, vu « v »")`.
  - `static void verifier(Configuration c, int total)` : calcule le propriétaire de chaque hôte (donc lève sur une étiquette invalide), refuse `REPLICA` sur un service (`ErreurConfiguration("service H/S : poser _REPLICA sur l'hôte")`), refuse un parent ou une dépendance entre hôtes de propriétaires différents (message : les deux objets et leurs propriétaires). Sans effet si `total <= 1`.
  - `static Configuration restreindre(Configuration c, int indice, int total)` : `verifier` puis ne garde que les hôtes et services du propriétaire `indice`, les membres de `groupesHotes` / `groupesServices` du pod (groupe vide conservé), les `escalades` et `dependances` dont les objets sont au pod ; contacts, groupes de contacts, périodes, commandes, ressources entiers. `total <= 1` : renvoie `c` tel quel.
  - `static int indice(String reglage, String nomHote, int total)` : `auto` lit l'entier après le dernier `-` de `nomHote` ; sinon `Integer.parseInt(reglage)` ; hors de `0..total-1` ou illisible : `ErreurConfiguration` avec le message.
  - `static String cleRedis(String cle, int total, int indice)` : `cle` si `total <= 1`, sinon `cle + ":" + indice`.
- Consomme : `Configuration` et ses enregistrements (`Supervise.options().variables()`, `options().parents()`, `Dependance.maitre/dependant` au format « hôte\nservice »), `ErreurConfiguration(String)`.

- [ ] **Étape 1 : écrire `PartageTest` (rouge)** avec une configuration construite à la main (hôtes `a`, `b`, `c`, `d`, services `a/s`, `b/s`) :
  - `sansPartageLaConfigurationEstInchangee` : `restreindre(c, 0, 1)` renvoie la même instance.
  - `lesDeuxMoitiesSontDisjointesEtCompletes` : pour quatre hôtes, `restreindre(c,0,2)` et `restreindre(c,1,2)` : union = tous les hôtes, intersection vide ; chaque service suit son hôte ; `proprietaire` égal à `floorMod("a".hashCode(), 2)`.
  - `l'étiquette l'emporte sur le hash` : hôte étiqueté `_REPLICA 1` dont le hash donne 0 va à l'indice 1 ; étiquetée `0` ou `1` selon.
  - `uneEtiquetteInvalideEstRefuseeAvecLeNomDeLHote` (valeur « a » et valeur « 2 » pour total 2).
  - `uneEtiquetteSurUnServiceEstRefusee`.
  - `uneDependanceOuUnParentAcheval` : refus, message contenant les deux noms et les deux propriétaires ; deux hôtes étiquetés ensemble : accepté.
  - `unGroupeSansMembreDuPodResteDefini` : le groupe existe, `membres()` vide.
  - `lesEscaladesEtDependancesLocalesSontGardees`.
  - `indiceAuto` : `guetteur-1` donne 1 avec total 2 ; `guetteur-abc` et `guetteur-2` (total 2) lèvent `ErreurConfiguration`.
  - `cleRedis` : `guetteur:etats` pour total 1, `guetteur:etats:1` pour total 2 indice 1.
- [ ] **Étape 2 : lancer `mvn -q -o test -Dtest=PartageTest`** : doit échouer (classe absente).
- [ ] **Étape 3 : implémenter `Partage`** comme décrit. Le hash utilise `String.hashCode` sur le nom en minuscules.
- [ ] **Étape 4 : relancer** : vert.
- [ ] **Étape 5 : commit** `feat: Partage, réduction de la configuration à la moitié d'un pod`.

### Tâche 2 : réglages et branchement dans le démarrage

**Fichiers :** modifier `GuetteurProperties.java`, `ConfigurationGuetteur.java`, `Verification.java`, `GuetteurApplication.java`, `src/main/resources/application.properties` ; tests dans `src/test/java/com/homelab/guetteur/PartageDemarrageTest.java`.

**Interfaces :**
- Consomme : `Partage` (tâche 1).
- Produit : `GuetteurProperties.Partage(@DefaultValue("1") int total, @DefaultValue("auto") String indice)` et le champ `@DefaultValue Partage partage` à la fin de `GuetteurProperties` ; `Verification.executer(Path configuration, PrintStream sortie, int total)` (l'ancienne signature délègue avec `total = 1`).

- [ ] **Étape 1 : test rouge** `PartageDemarrageTest` : (a) `Verification.executer(racine, flux, 2)` sur une configuration temporaire dont une dépendance traverse (hôtes `h1`/`h2` d'indices différents par étiquettes) rend 1 et écrit « Configuration refusée » avec les deux noms ; avec `total` 1, rend 0 ; (b) une configuration valide à `total` 2 rend 0 et le message indique le nombre d'hôtes lus.
- [ ] **Étape 2 : voir échouer**, puis ajouter l'enregistrement `Partage` et l'argument de `Verification` ; `GuetteurApplication` : `--verifier REP [TOTAL]`.
- [ ] **Étape 3 : `ConfigurationGuetteur.donnees(...)`** : charger, puis `Partage.restreindre(charge, Partage.indice(p.indice(), nomHote, p.total()), p.total())` quand `total > 1` (`nomHote` : `System.getenv("HOSTNAME")`, sinon `InetAddress.getLocalHost().getHostName()`) ; le bean `Sauvegarde` utilise `Partage.cleRedis(redis.cle(), total, indice)`. Journaliser « partage : indice I sur N, H hôtes ». Documenter les réglages dans `application.properties` (`guetteur.partage.total=1`, `guetteur.partage.indice=auto`).
- [ ] **Étape 4 : suite complète** `mvn -q -o test` : verte. **Commit** `feat: réglages guetteur.partage, clé Redis par indice, vérification du découpage`.

### Tâche 3 : isolation des états entre deux instances

**Fichiers :** créer `src/test/java/com/homelab/guetteur/suivi/PartageEtatsTest.java` ; modifier le code de production seulement si le test le révèle (`Suivi`, `Base`, `Journal`, `CommandesExternes`, `Sauvegarde`).

**Interfaces :** consomme `Partage.restreindre`, `Partage.cleRedis`, `Sauvegarde(Magasin, Donnees)`, `Sauvegarde.Magasin` (interface à trois méthodes : `lire`, `ecrire`, `supprimer`), `Base.memoire()`, `Suivi`.

- [ ] **Étape 1 : écrire le test** : une `Configuration` de quatre hôtes ; deux `Donnees` (indices 0 et 1) ; deux `Sauvegarde` sur **le même magasin en mémoire** avec `cleRedis` différent ; chacune écrit puis relit : (a) les états d'un pod ne se retrouvent jamais dans l'autre ; (b) démarrer le pod 1 après que le pod 0 a écrit n'efface rien du pod 0 ; (c) avec la même clé (cas du défaut `total` 1), l'ancien comportement subsiste. Puis une base `Base.memoire()` partagée : un commentaire, un acquittement et un downtime posés sur un hôte du pod 0 ne sont ni lus ni effacés par le pod 1 ; `Journal.purger` à deux appelants laisse les événements récents.
- [ ] **Étape 2 : lancer** ; si un cas est rouge, corriger la production au plus petit (par exemple filtrer par les objets connus à la lecture de la base) et lancer le test de nouveau.
- [ ] **Étape 3 : suite complète verte ; commit** `test: deux instances partagent Redis et PostgreSQL sans se marcher dessus`.

### Tâche 4 : essai jetable du Thruk frontal (porte d'arrêt)

**Fichiers :** aucun dans le dépôt ; notes dans le commit de la tâche 5 (scratchpad pour les fichiers d'essai).

- [ ] **Étape 1 :** déployer dans un namespace jetable `guetteur-essai` deux Thruk (image `guetteur-thruk`) chacun branché sur un faux Livestatus (par exemple deux Guetteur de démonstration lancés depuis l'image `guetteur`, `configuration` vide) et un Thruk frontal avec deux `<peer>` `type = http`, `peer = http://<thruk>/thruk/`, `auth = <clé>` (nom exact et emplacement de la clé à lire dans la documentation de la version de Thruk de l'image). Ce travail se fait dans `guetteur-essai` seulement.
- [ ] **Étape 2 :** vérifier : (a) le frontal affiche les hôtes des deux backends sans doublon ; (b) un acquittement posé depuis le frontal arrive au bon Guetteur ; (c) la page d'un service reste utilisable. Résultat : **go** ou **no-go**. En cas de no-go, s'arrêter et revenir à l'utilisateur avec ce qui a échoué ; les tâches 1 à 3 restent valables.
- [ ] **Étape 3 :** supprimer le namespace `guetteur-essai` (créé par cette tâche, hors `app0000*`).

### Tâche 5 : manifestes Kubernetes

**Fichiers :** créer `k8s/statefulset.yaml`, `k8s/thruk-frontal.yaml`, `thruk/frontal.conf` ; modifier `k8s/thruk.yaml`, `k8s/ingress.yaml`, `k8s/kustomization.yaml`, `scripts/secrets-k8s.sh`, `.gitea/workflows/deploy.yaml` ; supprimer `k8s/deployment.yaml` une fois son contenu repris.

- [ ] **Étape 1 :** `k8s/statefulset.yaml` : le conteneur `guetteur` et le conteneur `thruk` de l'actuel Deployment, en StatefulSet `guetteur`, `replicas: 2`, `serviceName: guetteur` (Service sans adresse de cluster, ports 8080 du Thruk voisin), `podManagementPolicy: Parallel`, `updateStrategy: RollingUpdate`, `nodeSelector: mbelfares` conservé, `GUETTEUR_PARTAGE_TOTAL=2`, `GUETTEUR_PARTAGE_INDICE=auto`. Sondes : le conteneur `guetteur` garde la sonde de vie existante ; **sans modification** puisque les deux pods sont actifs.
- [ ] **Étape 2 :** `thruk/frontal.conf` : deux backends `http` (`guetteur-0.guetteur`, `guetteur-1.guetteur`, port 8080), avec ids distincts de ceux des Thruk voisins ; `k8s/thruk-frontal.yaml` : Deployment `thruk` (image `guetteur-thruk`) qui monte `frontal.conf` à la place de `guetteur.conf`, avec le htpasswd et la clé secrète du Secret ; `k8s/thruk.yaml` et `k8s/ingress.yaml` : le Service `thruk` et l'Ingress visent le frontal.
- [ ] **Étape 3 :** `scripts/secrets-k8s.sh` : ajoute au Secret `guetteur-secrets` la clé `thruk-cle` (générée par `openssl rand -hex 24`, jamais affichée) ; `deploy.yaml` : les tags `image:` des deux conteneurs du StatefulSet et du frontal (le `sed` ciblé cherche déjà les lignes `image:` de `guetteur` et `guetteur-thruk` : l'adapter au nouveau fichier).
- [ ] **Étape 4 :** vérifier hors ligne : `kubectl kustomize k8s/ >/dev/null` réussit ; `kubectl apply --dry-run=server -k k8s/` accepté sans toucher au cluster.
- [ ] **Étape 5 :** commit `feat: guetteur en StatefulSet à deux réplicas, Thruk frontal`.

### Tâche 6 : documentation, déploiement et vérification

**Fichiers :** modifier `CLAUDE.md`, `docs/nrpe-interne.md` (inchangé si sans objet), créer `docs/partage-de-charge.md`.

- [ ] **Étape 1 :** `docs/partage-de-charge.md` : règle de découpage, `_REPLICA` (exemple dans un modèle), réglages, limites (pas de haute disponibilité, placement sur un seul nœud, états remis à zéro au passage), commande `--verifier REP 2` ; `CLAUDE.md` : une ligne sur le partage et la clé Redis suffixée.
- [ ] **Étape 2 :** suite complète verte, branche poussée, CI verte, **fusion dans `main` seulement après l'accord de l'utilisateur** (le déploiement redémarre `guetteur` et supprime l'ancien Deployment ; coupure de l'ordre d'une minute).
- [ ] **Étape 3 :** après synchronisation Argo : `kubectl -n guetteur get sts,pods` (2/2 prêts chacun), Livestatus de chaque pod (`GET hosts` par `kubectl exec ... nc 127.0.0.1 6558`) : les deux moitiés sont disjointes et leur union fait 15 hôtes ; le Thruk frontal affiche 15 hôtes et 39 services, tous OK ; aucune alerte en double.
- [ ] **Étape 4 :** commit `docs: partage de charge`.

## Auto-relecture

- Couverture de la conception : règle de découpage (tâche 1), réglages et `--verifier` (2), états Redis et base (3), risque Thruk (4), StatefulSet, Service sans adresse de cluster, frontal, placement (5), documentation et vérification (6). La reprise des états actuels est un hors-objectif (aucune tâche).
- Types cohérents : `Partage.restreindre(Configuration, int, int)`, `Partage.indice(String, String, int)`, `Partage.cleRedis(String, int, int)` ; `Verification.executer(Path, PrintStream, int)`.
- Proportion : le plan reste plus court que la conception avec ses tests ; les corps de code restent à l'exécutant.
