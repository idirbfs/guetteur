# Qualité du code : SonarQube, couverture, points de sécurité revus

Date : 2026-12-19. Ce document dit comment le code est contrôlé, ce qui a été corrigé pour passer l'analyse SonarQube, ce qui reste
et pourquoi.

## Lancer l'analyse

Aucun serveur SonarQube n'est installé dans le dépôt ni sur le cluster du homelab : l'analyse se lance contre un serveur de votre choix.

```bash
mvn verify -Pcouverture                       # tests + rapport de couverture JaCoCo (target/site/jacoco/jacoco.xml)
mvn sonar:sonar -Dsonar.host.url=https://… -Dsonar.token=…     # ou sonar-scanner : lit sonar-project.properties
```

`sonar-project.properties` (racine) déclare les sources, les tests, les binaires et le rapport de couverture. Le profil Maven
`couverture` ne s'active que sur demande : la construction normale et l'image (`Dockerfile`) ne téléchargent pas JaCoCo.

**Couverture mesurée le 2026-12-19** : 87,4 % des lignes, 79,1 % des branches, 407 tests (8 ignorés : Redis et NRPE réels, sur demande).
Les classes les moins couvertes sont celles qui exigent un vrai Redis (`Verrou`, `RegistreRedis`), le point d'entrée (`GuetteurApplication`,
`ProgrammeWorker`) et la configuration Spring (`ConfigurationGuetteur`, 56 %). Pour les couvrir : `mvn test -Dtest.redis.url=redis://…`.

## Comment le code a été vérifié sans serveur SonarQube

Faute de serveur, le code a été passé à **PMD 7** avec un jeu de règles qui approche celles de Sonar Java (erreurs probables, bonnes
pratiques, complexité cognitive au seuil de 15, sécurité). Ce n'est pas SonarQube : l'analyse réelle peut trouver autre chose, et certains
signalements de PMD n'en sont pas (voir plus bas). La commande est reproductible avec le plugin `maven-pmd-plugin` 3.26.

## Ce qui a été corrigé

| Règle Sonar (équivalent) | Avant | Après |
|---|---|---|
| S3776 complexité cognitive supérieure à 15 | 17 méthodes (jusqu'à 45 : `Analyseur.analyser`, `Activateur.activer`, `Notificateur.demander`, `Ligne.get`, `ChargeurConfiguration.lire`, `Repartition.unites`…) | aucune au-dessus de 15 (trois méthodes sont exactement à 15, seuil non dépassé) |
| S1192 littéral dupliqué trois fois ou plus | 63 littéraux | constantes nommées (`HOST_NAME`, `ALIAS`, `GAUGE`…) |
| S1132 littéral à gauche d'une comparaison | 56 | 0 (sauf comparaisons à des variables) |
| S1068, S1172, S1128, S1854 champs, paramètres, imports, initialisations inutiles | `Scrutateur.validiteAnnonce`, `Sauvegarde.donnees`, `ClientNrpe.restant(delai)`, `ChargeurConfiguration.superviser(propres)`, 3 imports, 1 initialisation | supprimés |
| S1166 cause d'exception perdue | `PatternSyntaxException`, `SocketTimeoutException`, erreur JSON de l'endpoint | cause conservée (`ErreurLql`, `Refus`, `initCause`) |
| S1699 appel d'une méthode surchargeable dans un constructeur | `Donnees`, `Suivi` | classes `final` |
| S1181 attraper `Throwable` | `GroupeDeProcessus.tuer` | justifié : `MethodHandle.invokeExact` déclare `Throwable` |

Les réglages en dur (intervalles, bornes, délais, files) ont aussi été sortis du code : voir `docs/exploitation/reference-parametres.md`.
Un test (`ProprietesCoherenceTest`) refuse tout réglage absent de `application.properties` ou dont la valeur écrite diffère du défaut.

## Points de sécurité (« security hotspots ») revus

Ces lignes portent un commentaire `// NOSONAR` **avec la raison** : à marquer « revu / sûr » dans SonarQube.

| Règle | Lieu | Pourquoi c'est sûr |
|---|---|---|
| S4721 commande système | `Executant` (lancement d'un plugin), `GroupeDeProcessus` (`/bin/kill`) | jamais de shell ; le plugin vient de la configuration, dans un répertoire autorisé ; `kill` a des arguments fixes |
| S5443 répertoire public | `Executant` (sortie d'un plugin dans `/tmp`), `ValidateurEnsemble` | fichier `rw-------` ou répertoire `rwx------` créé par le processus |
| S4423, S5527 TLS faible | `ClientNrpe` | le protocole NRPE des agents existants impose TLS **anonyme** (ADH) ; la protection est `allowed_hosts` de l'agent |
| S2631, S5852 expression régulière | `Analyseur` (filtre Livestatus), `Mesures` | motif de l'utilisateur borné par une échéance de 2 s (`guetteur.livestatus.duree-regex-max`) ; l'autre motif a des alternatives disjointes |
| S1147 arrêt du processus | `GuetteurApplication`, `Runtime.halt(75)` | outils en ligne de commande ; le code 75 demande le redémarrage |
| S5304 variable d'environnement | `ConfigurationGuetteur` (`HOSTNAME`) | ordinal du pod, rien de secret |

## Ce qui reste (connu)

- **S107, trop de paramètres** : deux méthodes `@Bean` de `ConfigurationGuetteur` (`traitement`, `commandesExternes`) dépassent sept
  paramètres, comme souvent avec l'injection Spring ; le constructeur secondaire de `Configuration.Supervise` en a neuf.
- **PMD « méthode privée inutilisée »** (23) : faux positifs, ces méthodes sont appelées par des références de méthode (`this::lire`) que
  PMD ne suit pas sans le chemin de classe.
- **PMD « format de message invalide »** (20) : faux positifs, SLF4J prend l'exception en dernier argument.
- **Complexité à exactement 15** : `Executant.executerAsync`, `ServeurMetriques.demarrer`, `Scrutateur.creerLots` (au seuil, pas au-dessus).
- Un test dépend du contenu de `/tmp` (`ExecutantAsynchroneTest.leDelaiTueLePluginSansLaisserDeFichier`) : il compte les fichiers de sortie
  des plugins et échoue de temps en temps quand un autre processus écrit dans `/tmp` pendant qu'il tourne ; il passe seul.
