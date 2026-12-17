# Preuve Livestatus avec Thruk

Date : 2026-12-08. Thruk 3.34-1 (Ubuntu 24.04, dépôt OBS `home:naemon`), sans Naemon.

## Verdict

**L'approche A est faisable.** Thruk 3.34, non modifié, affiche l'hôte `guetteur-demo` (UP) et le service `ping` (OK)
servis par Guetteur.

## Vérifié

Les pages ont été rendues par la commande `thruk url`, sans navigateur : vue tactique, hôtes, services, détail d'hôte
et de service, informations sur le processus et de performance, journal, recherche, groupes (vue d'ensemble, résumé,
grille), commentaires, downtimes, notifications, configuration des hôtes, pannes réseau, vue combinée.

Après correction, aucune requête n'est refusée et le backend reste connecté.

## Enseignement

Une seule colonne inconnue (`status.cached_log_messages`) a fait passer **tout le backend** en DOWN pour la page
concernée. Le refus strict reste le bon choix tant que le jeu de requêtes grandit, mais chaque montée de version de
Thruk doit rejouer ce parcours.

## Écarts connus

- ~~`AuthUser` est accepté puis ignoré~~ : **corrigé depuis**. Vérifié le 2026-12-17 : `AuthUser: c1` rend les hôtes dont `c1` est contact, `AuthUser: personne` n'en rend aucun (`docs/mesure-exploitation.md`).
- Pas de délai à l'écriture : un client local qui ne lit pas retient une des 100 connexions.
- Quelques réponses restent approximatives (statistiques `std`, direction de tri inconnue, fins de ligne CRLF).
- Une connexion `KeepAlive` inactive est fermée après 10 s.

## Comparaison avec Naemon 1.6.0

Colonnes et types alignés sur `GET columns` (test `ReferenceNaemonTest`), en-têtes `stats_n` ajoutés.

Écarts volontaires, Naemon étant plus permissif :

- colonne inconnue : Naemon répond 200, Guetteur 400 (rien de silencieux) ;
- sur une liste, `~`, `~~`, `=~`, `<=` et `>` sont ignorés par Naemon (toutes les lignes sont rendues) ; Guetteur
  applique les expressions élément par élément et refuse `<=` et `>`.

## Non vérifié

- L'affichage dans un navigateur (mise en page, JavaScript, rafraîchissement).
- Les actions de Thruk : les commandes sont reçues, journalisées et sans effet.
- Les pages avec des données réelles : groupes, contacts, commentaires, downtimes et journal sont vides.
- Les filtres avancés et les gros volumes.
- `wrapped_json`, que Thruk ne demande pas tant que la version annoncée ne se termine pas par `-naemon`.

## Rejouer

```bash
mvn package
java -jar target/guetteur-0.0.1-SNAPSHOT.jar --logging.level.com.homelab.guetteur=DEBUG
sudo -u www-data thruk url 'status.cgi?style=hostdetail&hostgroup=all'
```

Backend Thruk : `/etc/thruk/thruk_local.d/guetteur.conf` (`type = livestatus`, `peer = 127.0.0.1:6558`).
