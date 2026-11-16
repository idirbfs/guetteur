# Durcissement des exécuteurs : conception

Suite annoncée au §8 de `2026-11-15-securite-profils-design.md`. Choix du concepteur, sans question à l'utilisateur.

## 1. SHELL
`ShellExecutor` vide l'environnement du processus (`pb.environment().clear()`) puis y met : la liste blanche
`scheduler.shell.variables-heritees` (défaut `PATH,LANG,LC_ALL,TZ`, `PATH` par défaut s'il manque), `HOME` et `PWD` = répertoire de
travail du run, puis les variables de l'application et de la chaîne. Répertoire de travail : sous-répertoire `run-<id>-…` de
`scheduler.shell.work-dir` (défaut : tmpdir), supprimé à la fin, repli sur le tmpdir si la création échoue. Limite assumée : pas
de prison (le shell garde les droits du pod). Timeout : existant (`waitFor` + `killTree`, code 124), vérifié par `ShellTimeoutTest`.

## 2. HTTP
`FiltreSortantHttp` (avant chaque appel et chaque redirection) : schéma http/https ; nom résolu à l'appel, TOUTES les adresses
contrôlées ; refusés : bouclage, adresse nulle, link-local, multicast, `reseaux-refuses` (services k8s), `suffixes-refuses`
(`.svc`, `.cluster.local`, `.internal`, `localhost`). Exceptions `hotes-autorises` (motifs de noms ou CIDR), `mode-strict` pour une
liste blanche exclusive. Redirections suivies à la main (`Redirect.NEVER`), 5 au plus. Refus : run `DONE_KO`, code 403. Le
manifeste du homelab autorise les services de vérification de santé (`SCHEDULER_HTTP_HOTES_AUTORISES`) pour ne rien casser.
Les tests autorisent `127.0.0.0/8` (propriété de test). Limite : le TOCTOU du DNS n'est atténué que par le cache de la JVM.

## 3. Droit de code
Nouvelle action `ActionDroit.EXECUTE_CODE` sur `TypeDroit.JOB` (code `<portée>:JOB:EXECUTE_CODE`, libellé « Écriture de code
exécutable »), sans implication de `READ`. Types concernés (`JobType.executeDuCode()`) : SHELL, SSH, SQL_SCRIPT, AGENT, K8S_JOB
(AGENT et K8S_JOB ajoutés à la demande : ils exécutent aussi du code arbitraire). Contrôle : `JobController` création, modification
(type voulu OU ancien type de code ; destination aussi si l'application change), éditeur de conception : avant toute validation
(`verifierDroitsDesJobs`) et après application (`ChangementsDePublication.aEcritDuCode`, qui couvre la restauration d'une version).
Migration V25 : lignes de droit (ancien regroupement, chaînes) + attribution aux profils `inclusion_auto='TOUT'` (ADMIN) ;
les environnements sont complétés par `CatalogueDroits` au démarrage. Seul ADMIN l'a : choix prudent, pas de rétro-attribution
aux profils `JOB:WRITE` (documenté dans le RUNBOOK).

## 4. Secrets
Vérifié : variables secrètes renvoyées en `***`, `secretRef` = référence, audit sans valeur. Ajout : une référence de secret de
type variable d'environnement ne peut pas désigner une variable de l'ordonnanceur (préfixes `DB_`, `SPRING_`, `SCHEDULER_`,
`KUBERNETES_`, `JAVA_`, `JDK_`, `AWS_`, `KEYCLOAK_`) même si le code d'application commence ainsi.

## 5. Kubernetes
`Role scheduler-secrets` : `get` limité par `resourceNames` (`chargeload-ssh` aujourd'hui). Procédure de création d'un secret de
connexion dans le RUNBOOK.
