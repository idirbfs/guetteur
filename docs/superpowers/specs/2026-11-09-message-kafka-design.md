# Job MESSAGE (publication sur Apache Kafka) — conception

Date : 2026-11-09. Statut : réalisé de façon autonome, décisions à relire (section 7). Tranche suivante de la
série des nouveaux types de job (après Connexion + SQL_SCRIPT + SSH). Ce document couvre le **back** ; le
formulaire de job et l'écran Connexions du front (dépôt séparé) feront une PR distincte.

## 1. Intention

Un job `MESSAGE` publie un message sur un topic Apache Kafka (l'instance du homelab, dossier `kafka/` : chart
Bitnami, KRaft, un seul nœud, listeners **PLAINTEXT** — aucune authentification ni TLS aujourd'hui). Le broker
cible est décrit par une **Connexion** de type `KAFKA` (même entité, même cloisonnement des secrets que JDBC
et SSH). Le support de SASL (PLAIN, SCRAM) et de TLS est prévu pour le jour où le broker sera durci : le
`secretRef` reste une référence, jamais une valeur en base.

RabbitMQ est hors périmètre : suite possible, par un autre `ConnexionType` (`AMQP`) et un autre exécuteur
(`MessageExecutor` est Kafka seulement, le type de job `MESSAGE` pourrait recevoir un champ `broker` plus tard).

## 2. Objectifs, non-objectifs, anti-objectifs

Objectifs : `ConnexionType.KAFKA` ; `JobType.MESSAGE` ; publication d'un message (clé, valeur, en-têtes) avec
acquittement du broker ; `POST /connexions/{id}/test` qui atteint le cluster et liste ses topics ; drapeau
`scheduler.message.enabled` (défaut `false`) ; masquage des secrets ; abort et délai.

Non-objectifs : consommation de messages ; transactions Kafka ; sérialiseurs Avro/Protobuf et registre de
schémas ; TLS mutuel (certificat client) ; propriétés de producteur libres ; création de topics ; messages
sans valeur (tombstones) ; RabbitMQ.

Anti-objectifs : une valeur de secret en base, dans l'audit, une réponse d'API, un log, la sortie d'un run **ou le
message publié** ; une validation TLS désactivée ou un contournement de la vérification du nom d'hôte ; une
classe Java ou une configuration JAAS fournie par l'utilisateur.

## 3. Conception

### 3.1 Connexion KAFKA

Colonnes existantes (aucune migration : `connexion.type` est un `varchar(8)`, `KAFKA` tient) :

- `host` / `port` : un serveur d'amorçage (port 9092 si absent), **ou** `options.bootstrapServers`
  (`"h1:9092,h2:9092"`, 10 entrées au plus). Les deux ensemble sont refusés (400, ambigu) ; aucun des deux aussi.
- `username` + `secretRef` : identifiant et référence du mot de passe SASL. Obligatoires si le protocole est
  `SASL_*` ; **interdits** sinon (un identifiant ignoré en silence serait trompeur).
- `options` (JSON, liste blanche stricte, tout autre champ est refusé) :
  - `securityProtocol` (obligatoire, choix explicite) : `PLAINTEXT` | `SASL_PLAINTEXT` | `SASL_SSL` | `SSL` ;
  - `saslMechanism` : `PLAIN` | `SCRAM-SHA-256` | `SCRAM-SHA-512` (obligatoire si `SASL_*`, interdit sinon) ;
  - `bootstrapServers` : voir ci-dessus ;
  - `caPem` : certificat(s) d'autorité en PEM (donnée publique, pas un secret) pour un broker dont le
    certificat n'est pas signé par une autorité du JVM (mkcert du homelab, autorité interne). Autorisé seulement
    avec `SSL` / `SASL_SSL` ; refusé s'il ne commence pas par `-----BEGIN CERTIFICATE-----`, s'il contient une
    clé privée ou dépasse 32 Ko.

`ConnexionService.problemeDOptions` délègue à `ConnexionKafka.problemeDOptions` (liste blanche, pas de secret,
pas de propriété dangereuse : le contrôle générique « nom de champ secret » reste appliqué avant). Les contrôles
qui croisent plusieurs champs (hôte, identifiant, référence de secret) sont dans
`ConnexionService.problemeDeChamps`, appelé à la création/modification (400) et par `verifierPourUsage`
(à chaque run et test, la connexion pouvant avoir été créée hors de l'API).

La configuration JAAS est **construite par l'exécuteur** à partir de `username` et du secret résolu, avec la classe
de module fixe du mécanisme (`PlainLoginModule` / `ScramLoginModule`) ; guillemets et antislash sont échappés
(pas d'injection d'une clause JAAS). Aucune propriété du producteur n'est lue des options : seules les quatre
clés de la liste blanche existent, donc ni `sasl.jaas.config`, ni `*.class`, ni `ssl.endpoint.identification.algorithm`,
ni `security.providers`.

TLS (`SSL`, `SASL_SSL`) : `ssl.endpoint.identification.algorithm=https` posé explicitement (vérification du nom
d'hôte), magasin de confiance = celui du JVM, ou `caPem` (`ssl.truststore.type=PEM`). Aucune acceptation aveugle.

### 3.2 Job MESSAGE

`taskPayload` = `{"connexion":"kafka-prod","topic":"commandes","key":"{{DATE_PRODUCTION}}","value":"…","headers":{"source":"app0000"}}`.

- `connexion`, `topic`, `value` obligatoires ; `key` facultative ; `headers` facultatif (objet, valeurs texte,
  50 au plus, noms `[A-Za-z0-9_.-]{1,128}`).
- `value` : texte, ou objet/tableau JSON (publié sérialisé en JSON compact, comme le corps d'un job HTTP).
  Sérialisation en chaînes UTF-8 (pas d'Avro).
- **Variables** `{{NOM}}` dans tout le payload, rendues par `renderPayload` / `TemplateRenderer` comme
  `HttpExecutor` (échappement JSON automatique dans les chaînes) ; variable inconnue : échec propre du run
  (`UnknownVariableException`, aucune connexion ouverte).
- Topic valide au sens de Kafka : `[A-Za-z0-9._-]{1,249}`, ni `.` ni `..` (contrôlé après rendu).
- **Plafond de taille** : clé + valeur + en-têtes ≤ 1 000 000 octets UTF-8 (sous le 1 Mio par défaut du broker et
  de `max.request.size`), contrôlé avant toute connexion.
- Succès = **acquittement du broker** (`acks=all`, `enable.idempotence=true`). Sortie du run : `topic=… partition=…
  offset=…` ; jamais le contenu du message. Code de sortie 0.
- Échec : message d'erreur du client Kafka, secrets masqués (`ExecutorSupport.fail`).

### 3.3 Secrets et fuite dans le message

Le masquage de la sortie d'un run ne protège pas le message **réellement envoyé** : une variable `SECRET`
référencée dans `value` partirait en clair sur le topic. Décision : **refus**, deux contrôles.

1. Avant rendu : une variable référencée par le payload (`{{NOM}}`) dont la valeur est une valeur secrète
   (`VariableService.secretValues`) fait échouer le run : « La variable secrète « NOM » ne peut pas être publiée
   dans un message ». Rien n'est envoyé, aucune connexion n'est ouverte.
2. Après rendu : si la clé, la valeur ou un en-tête contient la valeur d'un secret (secrets des variables et mot de
   passe de la connexion, formes brute et échappée JSON), le run échoue (« Le message contient la valeur d'un
   secret : publication refusée »). Couvre un secret recopié en dur ou une variable non secrète qui le contient.

Le mot de passe SASL est lu par le `SecretProvider` après `verifierPourUsage` (nom de secret propre à l'application,
sans lecture en cas d'écart) et ajouté à `ExecutorSupport.ajouterSecrets` **avant** toute connexion, puis
recherché sous sa forme échappée JAAS aussi.

### 3.4 Délai, abort, fermeture, sémantique

- Délai = `timeoutSeconds` du job (borné à 86 400 s). `max.block.ms` et `delivery.timeout.ms` sont posés à ce
  délai (`request.timeout.ms` = min(30 s, délai)). Une **échéance globale** couvre aussi l'attente de
  l'acquittement : dépassée, le producteur est fermé de force et le run échoue (« Délai dépassé (N s) »).
- `abort(run)` : drapeau (aucun envoi si l'abort précède `send`) + fermeture forcée du producteur
  (`close(Duration.ZERO)`) ; l'attente de l'acquittement scrute le drapeau (tranches de 100 ms), donc l'abort est
  pris en compte même si la fermeture ne fait pas échouer la promesse.
- Le producteur est **toujours fermé** (`finally`), une seule fois (drapeau atomique).
- **Au moins une fois** : le moteur rejoue un run en échec (retries) ; si le message a été accepté mais que
  l'acquittement s'est perdu (délai, abort, panne réseau), il sera publié de nouveau. L'idempotence du producteur
  ne couvre que les ré-émissions internes d'une même session. Les consommateurs doivent dédoublonner (ex. clé
  fonctionnelle, `{{DATE_PRODUCTION}}` en en-tête).

### 3.5 Test de connexion

`POST /connexions/{id}/test` : client d'administration (`Admin`) ouvert avec la même configuration, délai de
10 s, métadonnées du cluster (brokers) et liste des topics non internes (10 noms au plus dans le message).
Type désactivé : « Type désactivé : scheduler.message.enabled ». Jamais de secret dans le message.

### 3.6 Drapeau, dépendance, tests

`scheduler.message.enabled=false` par défaut (`application.properties`), `true` dans le profil de test.
Dépendance `org.apache.kafka:kafka-clients` (version du BOM Spring Boot 3.4.1 : 3.8.1). Un `MockProducer`
(fourni par `kafka-clients`) est injecté par une fabrique de producteur (`FabriqueProducteur`) ; une sonde
(`SondeKafka`) remplace le client d'administration. Pas de broker embarqué (Docker indisponible, JDK 27).

## 4. Contraintes du projet respectées

Contrôleur inchangé dans son double mapping ; pas de migration ; transitions d'état des runs uniquement par
`ExecutorSupport` (`start`, `succeed`, `fail`) ; audit sans secret ; tout en français ; ACL par application
héritées de `ConnexionController`.

## 5. Limites connues

- Au moins une fois (3.4). Pas de TLS mutuel. Pas de propriétés de producteur libres.
- SASL sur un JDK ≥ 23 avec `kafka-clients` 3.8 : l'API `Subject.getSubject` y est restreinte et la
  connexion SASL peut échouer ; l'image de production est en Java 21 (Dockerfile), où le cas ne se pose pas.
  Les tests ne peuvent pas l'exercer (pas de broker) : seul le **format** de la configuration est testé, et
  la construction réelle du client (analyse JAAS, PEM) est vérifiée hors connexion.
- L'idempotence (`enable.idempotence`) exige, si le broker applique des ACL, le droit `IDEMPOTENT_WRITE` du
  cluster pour l'utilisateur.
- `PLAINTEXT` envoie le message en clair : réservé à un réseau de confiance (c'est l'état du homelab).
- Le `/test` ne vérifie pas le droit d'écriture sur un topic donné.

## 6. Ce qui est laissé au réalisateur

Nommage des classes, format exact de la sortie, messages d'erreur.

## 7. Décisions du réalisateur (à relire)

- Même entité Connexion, nouveau type `KAFKA`, sans migration.
- `securityProtocol` obligatoire (pas de défaut silencieux sur le mode le moins sûr) ; liste blanche stricte des
  options plutôt qu'une liste noire ; JAAS construit côté serveur.
- `caPem` public dans les options plutôt qu'un secret de magasin de confiance (un PEM de certificat n'est pas un
  secret ; pas de mot de passe de magasin à gérer).
- Refus (et non masquage) d'une variable secrète dans le message ; deux contrôles (nom puis valeur).
- Valeur texte ou JSON sérialisée ; pas d'Avro. Plafond 1 000 000 octets (constante, pas de propriété).
- Succès = acquittement `acks=all` ; au moins une fois, documenté.
- `/test` liste les topics (diagnostic utile) plutôt qu'un simple ping.
- `ConnexionService.jobsReferencant` couvre aussi `MESSAGE` (garde de suppression et de renommage).
