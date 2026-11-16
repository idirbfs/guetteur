# Jalon 3 : déclencheurs webhook et variables entre jobs

## Webhook

- `ScheduleType.WEBHOOK` : le tick ne le planifie jamais (comme MANUAL). Une chaîne dont le seul déclencheur est un
  webhook ou manuel reste éligible à la création par lien d'application.
- Appel : `POST /api/v1/hooks/{id}` (et `/api/hooks/{id}`), en-tête `X-Hook-Token: <jeton>` (pas `Authorization` :
  avec OIDC activé, un `Bearer` serait lu comme un JWT). La route est la seule ouverte sans OIDC dans `SecurityConfig` ;
  elle s'authentifie par le jeton.
- Jeton : 32 octets aléatoires (base64url), généré à la création (réponse de `POST /triggers`, une seule fois) ou par
  `POST /triggers/{id}/webhook/rotate` ; seul le SHA-256 est stocké (`job_trigger.webhook_token_hash`), jamais écrit
  dans l'audit ni renvoyé ensuite (`@JsonIgnore`). Comparaison en temps constant. Tout échec d'authentification
  (déclencheur inconnu, non WEBHOOK, désactivé, sans jeton, jeton faux) répond 401 sans distinction.
- Débit : fenêtre fixe d'une minute en mémoire, par déclencheur (`scheduler.webhook.limite-par-minute`, 30) et par
  adresse distante pour les échecs d'authentification (`scheduler.webhook.echecs-par-minute`, 10) : 429. Par
  réplique (2 répliques : la limite effective peut doubler).
- Idempotence : en-tête `Idempotency-Key` (<= 128 caractères) ; table `webhook_appel`. Même clé : 200 avec la même
  production (`rejoue: true`), rien de recréé. Sans clé : pas d'idempotence autre que « une production par chaîne et date ».
- Règles : fenêtre horaire (si définie) et calendrier (si défini) sont respectés (422 sinon). Production existante pour la
  date de production : 409 avec son id (même contrat « une par chaîne et date » que le tick). Sinon création comme
  `Engine.fire` (runs WAITING, productions liées, avancement après commit). Désactivé : 401.
- Corps JSON facultatif (<= 64 Ko) : `webhook_mapping` (lignes `NOM=chemin.json`, <= 20) désigne les champs devenant
  variables de la production (jamais un champ libre : un appelant ne peut pas écraser une variable arbitraire). Chemin
  absent : variable non définie. Valeur scalaire <= 1000 caractères, sinon 422. Noms valides et non réservés.
- Audit `WEBHOOK_FIRE` (cible `chain <id>`) : déclencheur, production, clé d'idempotence, noms des variables, jamais leurs
  valeurs ni le jeton. Rotation : `ROTATE_WEBHOOK_TOKEN`. La rotation n'incrémente pas `chain.version` : le jeton n'est pas
  dans la conception ni dans l'instantané et la publication ne le touche pas.
- Métrique `scheduler_webhook_appels_total{resultat}`.

## Variables de production

- Table `production_variable` : entrées (`run_id` nul : webhook, sous-chaîne parente) et sorties (`run_id` : run
  producteur, vues seulement si ce run est `DONE_OK`).
- Priorité (la dernière l'emporte) : prédéfinies < application < chaîne < entrées de production < sorties (ordre
  d'enregistrement : à nom égal, la sortie du run le plus récent l'emporte). Une sortie est visible de tout run de la
  même production (pas de restriction aux seuls descendants : documenté, deux branches parallèles qui publient le même
  nom se disputent la valeur).
- Déclaration : SHELL : lignes `##sortie NOM=valeur` sur stdout, ou lignes `NOM=valeur` écrites dans le fichier dont le chemin
  est dans `APP0000_SORTIES` (fichier : pas de limite de tampon stdout) ; HTTP : `job.sorties` = lignes `NOM=chemin.json`
  (`a.b[0].c`) appliquées au corps de réponse 2xx ; SQL_SCRIPT : lignes `NOM=colonne` (libellé ou rang 1-based) lues sur la
  première ligne du premier résultat. Sortie déclarée mais absente : le run échoue (contrat explicite). K8S_JOB et AGENT :
  pas de sorties (limite).
- Enregistrées AVANT la transition `DONE_OK` (les étapes aval, avancées après, les voient). Valeurs masquées de tout secret
  du run puis tronquées à 1000 caractères ; 50 sorties au plus par run ; noms valides et non réservés (`APP0000_SORTIES` réservé).
- SHELL : variables d'environnement ; HTTP et K8S_JOB : `{{NOM}}`. Les agents reçoivent aussi les sorties (LANCER).
- Lecture : `GET /productions/{id}/variables` (droit PRODUCTION READ) : nom, valeur, source (ENTREE | SORTIE), run.

## Sous-chaîne

Payload SUB_CHAIN : `variables` `{"CIBLE_FILLE": "SOURCE_PARENT"}` (valeur du parent, secrets refusés) copiée dans les entrées
de la production fille À SA CRÉATION (fille adoptée ou reprise : inchangée) ; `sorties` `{"CIBLE_PARENT": "SOURCE_FILLE"}` :
variables de la fille (entrées ou sorties) devenant sorties de l'étape parente à la fin OK de la fille. Source absente : étape KO.
