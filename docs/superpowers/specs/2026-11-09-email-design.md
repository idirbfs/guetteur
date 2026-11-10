# Job EMAIL (SMTP) — conception

Date : 2026-11-09. Branche `feat/email` (partie de `feat/connexions`). Suite du chantier des nouveaux types de job
(après Connexion + SQL_SCRIPT + SSH). Ce document couvre le **back** ; l'écran front est hors périmètre.

## 1. Intention

Une chaîne doit pouvoir envoyer un courrier (rapport de fin de traitement, alerte métier) par un serveur SMTP.
On réutilise l'entité **Connexion** : un nouveau type `SMTP` décrit le serveur, son compte et son adresse
d'expéditeur ; le mot de passe n'est qu'une référence (`secretRef`) lue par `SecretProvider`, comme pour JDBC et SSH.
Un job `EMAIL` désigne la connexion par son nom dans son `taskPayload`.

## 2. Objectifs, non-objectifs, anti-objectifs

Objectifs : `ConnexionType.SMTP` ; `JobType.EMAIL` + `EmailExecutor` (jakarta mail, implémentation Angus) derrière
`scheduler.email.enabled` (défaut `false`) ; test de connexion SMTP (`POST /connexions/{id}/test`) sans envoi ;
variables `{{NOM}}` dans le sujet, le corps et les adresses ; texte seul par défaut, HTML en option.

Non-objectifs : pièces jointes ; modèles de courrier ; OAuth2/XOAUTH2 ; file d'attente ou envoi différé ; adresse
d'expéditeur choisie par le job ; noms d'affichage (`"Nom" <a@b>`) dans les adresses ; écran front.

Anti-objectifs (un échec même si « ça marche ») : une valeur de secret dans la base, l'audit, une réponse d'API, un
log, la sortie d'un run **ou un courrier envoyé** ; un en-tête de courrier forgé par une variable (CR/LF) ; une
authentification en clair sur le réseau ; un certificat TLS accepté sans validation.

## 3. Conception

### 3.1 Connexion SMTP

`host` (obligatoire) et `port` (facultatif : 465 si `ssl`, sinon 587 si `starttls`, sinon 25), `username` et `secretRef`
(mot de passe) vont ensemble ou pas du tout. `options` JSON : `{"starttls":true,"ssl":false,"from":"ordonnanceur@homelab.local"}`.
- `from` obligatoire (adresse nue valide) ; `starttls` et `ssl` booléens (défaut `false`), jamais tous deux vrais ;
  toute autre clé est refusée (faute de frappe, ou tentative d'injecter une propriété JavaMail) ; aucun champ de
  secret dans les options (mêmes règles que JDBC/SSH, `ConnexionService.problemeDOptions`).
- Avec un compte (`username` + `secretRef`), `ssl` ou `starttls` est **obligatoire** : jamais de mot de passe en clair.
- `secretRef` cloisonné par application (`problemeDeReference`), contrôle refait à chaque run et test
  (`verifierPourUsage`), sans lire le secret en cas d'écart.
- Le type tient dans la colonne `connexion.type` (`varchar(8)`) : pas de migration.

### 3.2 Payload du job

`{"connexion":"smtp-interne","to":["a@x.fr"],"cc":[],"bcc":[],"subject":"…","body":"…","html":false}`.
`connexion`, `to` (au moins une adresse) et `subject` obligatoires ; `body` facultatif (vide) ; `html` booléen.
Champ inconnu refusé (notamment `from` : l'expéditeur vient de la connexion, un job ne peut pas usurper une adresse).

Plafonds : 50 destinataires (to + cc + bcc), sujet 255 caractères, corps 100 000 caractères (après rendu),
adresse 254 caractères.

### 3.3 Variables et sécurité du contenu

- Le JSON est lu **avant** le rendu ; chaque champ texte est ensuite rendu séparément (`TemplateRenderer.renderTexte`,
  substitution brute en une passe, `{{NOM}}` ; variable inconnue : `UnknownVariableException`, échec propre). Une
  valeur de variable ne peut donc jamais modifier la structure du payload. Une variable = une adresse (pas de liste).
- **Anti-injection d'en-têtes** : après rendu, les adresses et le sujet ne doivent contenir aucun caractère de
  contrôle (CR, LF, NUL…, U+0085, U+2028, U+2029) : le run échoue, la valeur n'est jamais « nettoyée » ni envoyée.
  Adresses : forme nue `local@domaine` stricte, sans espace, `<>`, `,` ni `;`.
- HTML : en mode `html:true`, les valeurs substituées dans le corps sont échappées (`& < > " '`) ; le sujet est
  toujours du texte. Une variable ne peut pas injecter de balise.
- **Secrets** : le masquage de la sortie d'un run ne protège pas un courrier réellement parti. Le courrier est donc
  **refusé** (rien n'est envoyé, rien n'est lu chez le serveur) si (a) une valeur substituée est égale à la valeur d'une
  variable secrète du run ou au mot de passe de la connexion, ou (b) le texte rendu (adresses, sujet, corps) contient
  la valeur d'un secret de 4 caractères ou plus. Message sans valeur.

### 3.4 Envoi

- Session JavaMail **par run** (jamais `Session.getDefaultInstance`, jamais `mail.debug`, qui imprimerait le mot de
  passe). Propriétés : délais de connexion, lecture et écriture = `timeoutSeconds` du job (60 s par défaut) ; `starttls`
  → `starttls.enable` + `starttls.required` (pas de repli en clair) ; `ssl` → `ssl.enable` ; `ssl.checkserveridentity`
  explicite à `true` (vérification du nom d'hôte) ; protocoles TLS 1.2 et 1.3 ; jamais `ssl.trust`.
- Autorité privée : `scheduler.email.ca-file` (facultatif) désigne un fichier PEM dont les certificats **s'ajoutent**
  aux autorités du JVM pour les connexions SMTP (CA mkcert/interne). Sans lui, seules les autorités du JVM comptent.
- `sendpartial=false` : si un destinataire est refusé au `RCPT`, rien n'est envoyé (pas de courrier à une partie).
- Délai global : le délai du job borne l'ensemble (connexion, TLS, authentification, envoi) ; à l'échéance, comme à
  l'`abort`, les sockets du run sont fermés (fabrique de sockets qui les suit), ce qui libère le thread. Un `abort`
  posé avant l'envoi l'empêche. Limite : en TLS implicite, JavaMail crée le socket TCP avant de le confier à la
  fabrique TLS ; l'abort pendant la phase de connexion TCP n'agit donc qu'à son terme (bornée par le délai de connexion).
- Message d'échec : texte de l'exception et de ses causes (JavaMail met la vraie cause, refus `550` ou erreur de
  certificat, dans une exception chaînée), masqué par `ExecutorSupport` ; « Délai dépassé » ou « Run annulé » en priorité.
- Succès = message **accepté** par le serveur (réponse 250 du `DATA`) : `succeed(run, 0, "smtp", résumé)`. Le résumé
  indique le serveur, les nombres de destinataires, le sujet et la réponse du serveur (identifiant de file) ; jamais
  le corps ni les adresses. Une erreur à la fermeture (`QUIT`) après acceptation n'est pas un échec.
- Transitions d'état uniquement par `ExecutorSupport` (`start`, `succeed`, `fail`).

### 3.5 Sémantique de livraison : au moins une fois

Le moteur rejoue un run en échec (`RunStateService.handleFailure`, retries du job). Un envoi dont l'issue est
incertaine (délai ou coupure entre l'envoi du corps et la réponse du serveur) est vu comme un échec, donc **rejoué** :
le destinataire peut recevoir le courrier deux fois. Il n'y a ni déduplication ni identifiant d'idempotence côté
SMTP. Conseils d'exploitation : `retryCount` à 0 pour un courrier qui ne doit pas être doublé ; un run `RUNNING`
perdu après un crash est réconcilié `DONE_KO` et **n'est pas rejoué automatiquement** (le courrier a pu partir). Si
l'enregistrement du résultat échoue après acceptation, le run n'est jamais rejoué (il reste `RUNNING` puis est
réconcilié).

### 3.6 Test de connexion

`POST /connexions/{id}/test` pour une connexion SMTP : connexion, TLS et authentification, **sans envoyer de courrier**
(`ok` + message sans secret, jamais 500). Type désactivé : « Type désactivé : scheduler.email.enabled ».

### 3.7 Garde de suppression

`ConnexionService.jobsReferencant` considère aussi les jobs `EMAIL` : une connexion SMTP citée par un job ne se
supprime ni ne se renomme (409).

## 4. Tests

Serveur SMTP embarqué GreenMail 2.1.15 (dépendance `test`, compatible JDK 27 et Jakarta Mail 2.1) et `MiniSmtp`
(serveur programmable des tests, pour `RCPT` refusé, absence de réponse après le corps, coupure au `QUIT`, bannière
lente). Certificat de test généré par `keytool` (`TlsDeTest`), accepté via `scheduler.email.ca-file`. Succès (destinataires to/cc/bcc, sujet, corps reçus), variable
rendue, variable inconnue, CR/LF refusé (sujet et adresse, y compris via une variable), adresse invalide, plafonds,
secret hors application, mot de passe erroné (sans fuite), variable secrète refusée, mot de passe de la connexion
refusé dans le corps, TLS implicite avec autorité privée (succès) et sans elle (refus, validation active), STARTTLS exigé
mais non proposé (refus), délai dépassé, abort, `HTML` échappé, `/test` (ok, type désactivé, mauvais mot de passe),
validation des options dans l'API (400), double mapping, garde de suppression.

## 5. Décisions de l'implémenteur

- **Dépendance** : `org.eclipse.angus:angus-mail` (version du BOM Spring Boot, 2.0.3), pas `spring-boot-starter-mail` :
  la session est construite par run à partir d'une Connexion, `JavaMailSender` et ses propriétés globales ne servent à rien.
- **Rendu par champ** plutôt que du payload entier (contrairement à `HttpExecutor`) : un payload JSON rendu en bloc laisse
  une valeur de variable altérer la structure quand le marqueur est hors chaîne, et le rendu « JSON » traite mal un sujet qui
  commence par `[` ou un corps contenant des guillemets. Ajout de `TemplateRenderer.renderTexte` (substitution brute).
- **Authentification refusée sans TLS** (400 à la création, échec du run sinon). Conséquence : les tests d'authentification
  passent par du TLS réel, d'où `scheduler.email.ca-file` (fonctionnalité d'exploitation utile en soi pour une autorité
  privée) et un keystore généré par `keytool` dans les tests.
- **Secrets : refus, pas masquage** (voir 3.3). Seuil de 4 caractères pour la recherche de valeur dans le texte (éviter
  qu'un secret d'un caractère bloque tout) ; l'égalité exacte d'une valeur substituée, elle, est refusée sans seuil.
- **Expéditeur fixé par la connexion**, pas par le job ; pas de noms d'affichage ; pas de pièces jointes.
- **`bcc` accepté** (hors liste d'origine) ; il compte dans le plafond de destinataires et n'apparaît jamais dans la
  sortie du run (seulement un nombre).
- **Clés d'options inconnues refusées** pour SMTP (JDBC et SSH restent tolérants : comportement existant inchangé).
- **Limite des tests TLS** : GreenMail ne propose pas STARTTLS ; le succès de STARTTLS n'est donc pas testé de bout en bout
  (seul « STARTTLS exigé mais non proposé : refus » l'est). Le TLS implicite l'est, avec le même chemin de fabrique de sockets.
- **Sockets suivis** (fabrique `SocketFactory` + `SSLSocketFactory`) plutôt que `Transport.close()` : celui-ci est
  `synchronized` comme `sendMessage` et ne libère donc pas un envoi bloqué.
