# Configuration versionnée en base

Cette fonction garde en base chaque version des fichiers `.cfg` déposés sur un NAS, permet de programmer leur mise en service à
une date précise et de revenir en arrière. Elle est **désactivée par défaut** : sans `guetteur.versionnee.racine`, Guetteur lit
`guetteur.configuration` comme avant. Conception : `docs/superpowers/specs/2026-12-18-configuration-versionnee-design.md`.

## Principe

Le NAS (un système de fichiers monté) contient **un dossier par application**. Chaque dossier porte tous les `.cfg` de cette
application (hôtes, services, commandes, modèles), éventuellement dans des sous-dossiers. Les dossiers dont le nom commence
par un point sont ignorés.

- Chaque minute, **une seule instance** (la cheffe, désignée par un verrou Redis) lit le NAS. L'état d'une application n'est
  retenu que si ses fichiers sont **identiques à deux lectures de suite** : un fichier à moitié copié n'est jamais pris.
- Les fichiers sont normalisés (fins de ligne unifiées, espaces de fin de ligne et lignes vides retirés, indentation gardée)
  puis une empreinte SHA-256 est calculée. Une empreinte nouvelle crée une **version** ; un état nouveau d'une application
  crée un **lot** (l'état complet de l'application à cet instant).
- La base ne garde pas le fichier brut : chaque version est enregistrée découpée (objets, directives, ressources `$USERn$`).
  Guetteur régénère un `.cfg` canonique pour son chargeur habituel.
- Le lot est validé avec la même vérification que `--verifier` sur l'ensemble de toutes les applications. Un lot refusé est
  enregistré avec sa raison et n'est jamais activé.
- La date d'activation vient d'une **annonce** (voir plus bas). Sans annonce, le lot est programmé tout de suite.
- À l'heure dite, la cheffe valide **de nouveau** l'ensemble (les autres applications ont pu changer), puis écrit une ligne
  « ensemble actif ». Chaque instance relit cette ligne toutes les 5 s, régénère les `.cfg` dans son répertoire local et
  recharge à chaud, comme `RESTART_PROGRAM`. Toutes les instances chargent donc le même ensemble.
- Un lot qui échoue à l'activation passe en `ECHEC` et l'ancien lot de l'application reste actif.

Statuts d'un lot : `PROGRAMME`, `ACTIF`, `REMPLACE` (dépassé par un lot plus récent), `REFUSE` (refusé à la création), `ECHEC`
(refusé à l'activation), `ANNULE`. Origines : `ANNONCE`, `SCRUTATION`, `RETOUR`.

Un lot plus récent remplace les lots encore programmés de la même application dont l'activation est égale ou postérieure à la
sienne.

## Mise en service

1. Monter le NAS en **lecture seule** dans chaque instance (volume partagé), par exemple sur `/srv/guetteur/nas`.
2. Régler `guetteur.base.url` : sans base commune, la fonction refuse de démarrer. Avec `guetteur.partage.total` supérieur à 1,
   `guetteur.redis.url` est aussi obligatoire.
3. Poser `guetteur.versionnee.racine=/srv/guetteur/nas`. Au premier démarrage, la cheffe importe tout sans attendre la
   stabilité et active ; les autres instances attendent jusqu'à deux minutes l'ensemble actif. Un NAS vide ou sans `.cfg`
   empêche donc le premier démarrage, avec le message « aucune configuration active après … ».

| Réglage | Défaut | Rôle |
|---|---|---|
| `guetteur.versionnee.racine` | vide | NAS ; vide : fonction inactive |
| `guetteur.versionnee.locale` | répertoire temporaire du système | où chaque instance régénère les `.cfg` actifs |
| `guetteur.versionnee.scrutation` | `1m` | lecture du NAS |
| `guetteur.versionnee.activation` | `5s` | la cheffe active les lots échus |
| `guetteur.versionnee.suivi` | `5s` | chaque instance relit l'ensemble actif |
| `guetteur.versionnee.annonce` | `1h` | durée de validité d'une annonce |
| `guetteur.versionnee.port` | `0` | endpoint HTTP ; 0 : aucun |
| `guetteur.versionnee.adresse` | `127.0.0.1` | adresse d'écoute |
| `guetteur.versionnee.jetons` | vide | fichier des jetons des applications |
| `guetteur.versionnee.magasin` | vide | magasin PKCS12 pour TLS ; mot de passe : variable `GUETTEUR_VERSIONNEE_MOTDEPASSE` |

La migration `V5__configuration_versionnee.sql` crée les tables `config_fichier_version`, `config_lot`, `config_lot_fichier`,
`config_annonce`, `config_observation` et `config_actif`. Elles sont communes à toutes les instances.

## Déroulé d'une mise en production

L'application qui produit les `.cfg` (par exemple celle qui transforme un fichier Excel en commandes NRPE) fait deux choses,
**dans cet ordre** :

1. **Annoncer** : `POST /configuration/annonces` avec la date d'activation souhaitée. L'annonce est valable une heure.
2. **Déposer** les fichiers dans son dossier du NAS.

À la scrutation suivante (deux lectures identiques), Guetteur crée un lot à la date annoncée et rattache l'annonce. Si
l'application n'annonce rien, ou si l'annonce a expiré, le lot est programmé tout de suite. Une application qui dépose deux
fois de suite avant la date : le second lot remplace le premier.

## Retour arrière

`POST /configuration/applications/<application>/retour` avec l'identifiant d'un ancien lot crée un **nouveau lot** (origine
`RETOUR`) qui reprend les fichiers de l'ancien. Il est validé et activé comme les autres, à la date donnée (une date passée vaut « tout de suite ») ou tout de suite.
L'historique reste intact. Le NAS contient encore le contenu récent ; la scrutation ne le recrée pas, parce qu'elle compare
l'état du NAS au dernier état **vu** (table `config_observation`), pas à l'ensemble actif. Pour que le retour dure, corriger
ensuite le NAS.

## Endpoint HTTP

Chaque appel porte `Authorization: Bearer <jeton>`. Un jeton ne touche qu'à son application : jeton absent ou inconnu, 401 ;
jeton d'une autre application, 403. Les corps et les réponses sont en JSON. Chaque appel est journalisé (application, route,
code), jamais le jeton.

Annoncer (201 avec `annonce` et `expireLe` ; 400 si la date est passée ou illisible) :

```bash
curl -X POST https://guetteur:8443/configuration/annonces -H "Authorization: Bearer $JETON" \
  -d '{"application":"web","activableLe":"2027-01-01T00:00:00+01:00"}'
```

Lister les lots d'une application, le plus récent d'abord (200) :

```bash
curl https://guetteur:8443/configuration/applications/web/lots -H "Authorization: Bearer $JETON"
```

Annuler un lot programmé (200 ; 404 s'il n'existe pas ; 409 s'il n'est plus programmé) :

```bash
curl -X POST https://guetteur:8443/configuration/lots/42/annuler -H "Authorization: Bearer $JETON"
```

Revenir à un ancien lot (201 avec le nouveau lot ; 404 lot inconnu ; 409 lot d'une autre application ou refusé à la création ;
`activableLe` est facultatif) :

```bash
curl -X POST https://guetteur:8443/configuration/applications/web/retour -H "Authorization: Bearer $JETON" \
  -d '{"lot":40}'
```

### Jetons

Le fichier désigné par `guetteur.versionnee.jetons` contient une ligne `application;empreinte` par application, l'empreinte
étant le SHA-256 du jeton en 64 hexadécimaux minuscules ; `#` commente. Le jeton lui-même n'est jamais gardé.

```bash
JETON=$(openssl rand -hex 24)
echo "web;$(printf %s "$JETON" | sha256sum | cut -d' ' -f1)" >> /etc/guetteur/jetons-applications
```

Hors de la boucle locale, `guetteur.versionnee.magasin` est obligatoire (TLS) ; sans lui, Guetteur refuse de démarrer.

## Ce qui se passe quand ça va mal

- **NAS démonté, illisible, dossier d'application vide** : une erreur est journalisée et rien n'est modifié. La scrutation ne
  supprime jamais une supervision ; une application ne se retire pas en vidant son dossier.
- **Redis en panne** : personne ne scrute ni n'active, la configuration en place continue. La reprise est automatique.
- **Lot refusé** (`REFUSE`) : il reste visible avec sa raison (`GET .../lots`). Il n'est pas retenté tant que le NAS ne change
  pas.
- **Instance arrêtée pendant une activation** : elle rattrape au démarrage (elle charge la dernière ligne d'ensemble actif).

## Limites connues

- **Les secrets des `.cfg` (`$USERn$`) sont stockés en clair en base.** Limiter l'accès à la base en conséquence ; le
  chiffrement viendra plus tard.
- Les messages de refus citent les lignes du fichier **régénéré**, pas celles de l'original.
- Une application ne se supprime pas par le NAS (voir plus haut).
- Pas de purge : les anciennes versions et les anciens lots restent en base.
- La validation est celle de `--verifier` ; il n'y a pas de règles propres à l'entreprise (nommage, champs obligatoires).
- Le refus d'un lot n'est connu de l'application que si elle interroge `GET .../lots`.
