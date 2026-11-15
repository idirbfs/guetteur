# Renommage interne : Chain -> Application (et Application -> Groupe)

Côté produit, une « chaîne » s'appelle désormais une « application » et l'ancienne « application » (regroupement) un
« groupe ». Le code, le schéma SQL et les routes portent encore les anciens noms. Le script
`scripts/renommer-chain-en-application.py` aligne le code sur le vocabulaire produit, de façon mécanique et
reproductible. **Ce document décrit comment l'utiliser ; le renommage lui-même n'est pas appliqué dans cette branche.**

## Ce que fait le script

Renommage « par identifiant » (jamais par sous-chaîne brute), dans l'ordre :

0. l'étiquette texte `chain.groupe` devient `etiquette` (libère le mot « groupe ») ;
1. `Application` -> `Groupe` (entité, repository, services, contrôleur, tables `application*` -> `groupe*`) ;
2. `Chain` / `Chaine` -> `Application` ; `ChainDependency` -> `StepDependency` (`chain_dependency` -> `step_dependency`).

Il traite tous les fichiers `src/main/java` et `src/test/java` (contenu et noms de fichiers), puis génère **une**
nouvelle migration Flyway `V<n>__renommage_application.sql` (n = dernière version + 1) :
`ALTER TABLE ... RENAME`, `RENAME COLUMN`, renommage des index et contraintes explicites, et mise à jour des cibles
d'audit (`chain <id>` -> `application <id>`, `application <id>` -> `groupe <id>`). Le contenu est déduit du schéma réel :
les migrations existantes sont rejouées sur H2 (`MODE=PostgreSQL`) et le schéma lu dans `information_schema`
(il faut donc `java` et, de préférence, `mvn` dans le PATH ; sinon repli sur `~/.m2`). Les anciennes migrations ne sont
jamais modifiées.

Les chaînes littérales Java (messages, JPQL/SQL, chemins d'attributs, données de test) sont renommées « en plein »,
mot à mot (`chain`, `chaine`, `application`), pour que le code et les assertions des tests restent cohérents ; les
commentaires ne reçoivent que les identifiants composés. Le français accentué (« chaîne ») n'est jamais touché.

Choix de protection (voir les constantes en tête de script) :
- classes Spring/JDK (`SpringApplication`, `ApplicationContext`, ...) et classe de démarrage `Application.java` /
  `ApplicationTests.java` laissées intactes ;
- vocabulaire « sous-chaîne » (`SUB_CHAIN`, `SousChaine`, `subchain`) conservé ;
- `FilterChain` / `SecurityFilterChain` (framework) non touchés ;
- types de média (`application/json`) ; pointeurs `inst.at("/chain/...")` des tests lisant un instantané ;
- classe de démarrage : un fichier qui importe `com.homelab.app.Application` (Spring Boot) garde `Application` tel quel ;
- chaînes littérales des fichiers d'instantanés (`ChainSnapshotService`, `ReconstructeurDeConception`,
  `ComparateurDeVersions`) non réécrites : ce sont des clés JSON d'instantanés immuables déjà stockés en base ;
- la méthode `charger` de `MigrationHierarchieSupport` (schéma d'avant migration) garde les anciens noms ;
- routes : les contrôleurs `/chains` reçoivent **en plus** les alias `/applications` (`/api/v1/applications`,
  `/api/applications`) ; les anciennes routes `/chains` restent servies (compatibilité du front et des clients).
  L'ancien contrôleur `Application` devient `GroupeController` sous ses routes d'origine adaptées par la règle générale.

Option `--front` : renommage du front Angular (`src/app`, `.ts/.html/.scss/.css`, noms de fichiers compris), appels
`/chains` -> `/applications`. Il est volontairement séparé : le front ne doit passer qu'après le back déployé.

## Utilisation

```bash
# 1. Rapport sans rien écrire (fichiers modifiés/renommés, numéro et taille de la migration)
python3 scripts/renommer-chain-en-application.py --dry-run

# 2. Application au dépôt courant (backend)
python3 scripts/renommer-chain-en-application.py

# Options
#   --repo CHEMIN            racine du backend (défaut : répertoire courant)
#   --front CHEMIN           renomme aussi le front Angular
#   --migration-version N    force le numéro de migration
#   --sans-migration         ne génère pas la migration SQL
#   --rapport FICHIER        copie le rapport dans un fichier
```

Le script est idempotent : si `Chain.java` est absent et `Groupe.java` présent, il ne fait rien.

## Ordre recommandé

1. Fusionner d'abord toutes les PR en cours qui touchent à `Chain*` (sinon conflits massifs : ~240 fichiers).
2. Dépôt propre, sur une branche dédiée issue de `main` à jour ; `mvn test` vert **avant**.
3. `--dry-run`, relire le rapport (aucune collision de noms n'est attendue : le script s'arrête sinon).
4. Appliquer, puis `mvn test` complet (migrations H2 comprises). Les tests Postgres (zonky) valident la migration sur le vrai dialecte.
5. Relire le diff aux endroits listés ci-dessous (contrôles manuels), commiter, PR.
6. Déployer le back **avant** le front. Les routes `/chains` restant actives, l'ancien front continue de fonctionner.
7. Appliquer ensuite `--front` sur le dépôt `APP0000-UI`, `npx ng test --watch=false` et `npx ng build`, PR, déploiement.
8. Mettre à jour `CLAUDE.md` et les docs (`docs/*.md`) : le script ne touche que le code Java, le SQL de migration et le front.

## À contrôler à la main après application

- Messages d'erreur, libellés et commentaires en français contenant « chaîne » (accentué) : non réécrits.
- Clés JSON des réponses d'API : elles suivent les noms de champs Java (`chainId` -> `applicationId`, ancien objet `application` -> `groupe`) : le front doit être renommé avec `--front` dans le même temps.
- Instantanés `chain_version` déjà stockés : leurs clés JSON gardent les anciens noms (voulu) ; les lectures doivent
  continuer à les comprendre (tests `ApplicationVersion*Test`).
- SQL natif ou JPQL construit par concaténation : le script renomme les mots simples dans les chaînes qui ressemblent à
  du SQL, pas ailleurs ; vérifier les requêtes inhabituelles.
- Ressources hors Java (`application.properties`, `k8s/`, dashboards Grafana, règles Prometheus, noms de métriques :
  rien n'y est modifié). Les métriques et labels existants restent donc inchangés.
- Tests de migration qui chargent des données au schéma d'avant : le script ne protège que `MigrationHierarchieSupport.charger`.

## Risques

- **Migration non réversible par Flyway** : les tables et colonnes sont renommées sur place (pas de copie), donc rapide
  et sans perte, mais l'ancienne image ne tourne plus sur le nouveau schéma.
- **Déploiement à deux répliques** : pendant un `RollingUpdate`, l'ancienne réplique interroge d'anciens noms de
  tables pendant que la nouvelle migre. Prévoir un arrêt court (scale à 1 puis redéploiement), ou le faire hors des heures de tick.
- **Gros diff** (~240 fichiers) : conflits garantis avec toute branche ouverte ; d'où l'étape 1.
- Clés JSON d'instantanés et d'audit : les cibles d'audit sont migrées en SQL, les instantanés non (voulu).
- Les clients extérieurs utilisant `/chains` continuent de fonctionner (alias conservés) ; retirer ces alias est une
  décision séparée, à prendre plus tard.

## Retour arrière

- **Avant déploiement** : abandonner la branche (`git checkout main`), rien n'est perdu ; le script n'a aucun effet de bord hors du dépôt.
- **Après déploiement du back** : sauvegarde `pg_dump` faite avant (voir le runbook, section migrations), puis redéployer
  l'ancienne image et restaurer le dump. Alternative sans restauration : écrire une migration `V<n+1>` inverse
  (mêmes `RENAME` à l'envers) et redéployer l'ancienne image ; jamais de modification de la migration déjà appliquée.
- **Avant de commiter** : `git checkout -- . && git clean -fd` ramène l'arbre à l'état propre.

## Vérification réalisée

Le script a été appliqué sur une copie jetable du dépôt (HEAD détaché de `main`, état au 15/11/2026), suivi de
`mvn test` : 1236 tests, 0 échec, 0 erreur (236 fichiers Java modifiés dont 50 renommés, migration `V22`
générée, migrations rejouées sur H2 et sur Postgres embarqué). Une seconde exécution du script ne fait rien (idempotent).
Les tests ont été lancés avec `-DargLine=-Dnet.bytebuddy.experimental=true` (nécessaire avec le JDK 27 local, Mockito/Byte Buddy).
Les premières passes avaient révélé les cas traités ci-dessus (chemins d'attributs JPA, données de test, import de la
classe de démarrage, test de migration par paliers) : en cas de nouvel échec après évolution du code, ajuster les règles du script.
