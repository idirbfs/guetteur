# Répartition dynamique des hôtes entre les réplicas

Date : 2026-12-15. Construite. Mode d'emploi : `docs/partage-de-charge.md`, section « Répartition dynamique ».

## Intention

Le partage de charge à deux Guetteur fige le découpage au démarrage (`_REPLICA` ou hash du nom) : il faut étiqueter à la main,
il ne tient pas compte de la charge réelle, un pod tombé laisse sa moitié sans supervision, et changer le nombre de réplicas
change tout. Demande : ne plus étiqueter, répartir sur le nombre de réplicas vivants en tenant compte de la charge par période.
`_REPLICA` reste, comme épinglage facultatif.

## Objectifs, hors-objectifs

Objectifs : répartition qui suit les réplicas vivants (ajout, perte) ; charge pondérée par la durée mesurée des contrôles et
par les heures où leur période de contrôle est ouverte ; peu d'hôtes déplacés à chaque calcul ; plus de refus pour un parent ou
une dépendance entre deux hôtes ; le mode statique est inchangé.

Hors-objectifs : répartir les services d'un même hôte entre réplicas ; mesurer la
charge autrement que par la durée des contrôles (CPU, mémoire des pods).

## Approches

1. **Chef Redis, application par redémarrage.** Un chef (verrou Redis existant) publie l'affectation ; un pod dont les hôtes
   changent redémarre (code 75). Premier jet : simple, mais tous les hôtes du pod s'interrompent le temps d'un démarrage.
   Gardée comme repli si l'application à chaud échoue.
2. **Chef Redis, rechargement à chaud (retenue, construite ensuite).** Même chef, même affectation ; `Donnees.appliquer`
   remplace les hôtes d'un bloc en gardant l'objet des hôtes qui restent, et chaque composant qui suit les hôtes s'inscrit
   comme écouteur. Évite le redémarrage ; coût : tout composant à état par objet doit gérer l'entrée et la sortie.
3. **Hash cohérent des réplicas vivants, sans chef.** Aucune coordination, mais aucune pondération par la charge.

## Conception

- `repartition.Charge` : charge d'un hôte pour chacune des 168 heures de la semaine, `Σ durée / intervalle` des contrôles actifs
  de l'hôte et de ses services, multiplié par la part de l'heure où leur `check_period` est ouverte (4 échantillons par
  heure, exceptions de date comprises sur la semaine à venir). Durée : `execution_time` des états Redis, plancher 0,05 s.
- `repartition.Repartition` : unités (hôtes liés par parent ou dépendance, union-find) ; épinglage `_REPLICA` ; les unités
  libres restent chez leur ancien propriétaire jusqu'à sa part moyenne + `tolerance`, les autres vont au réplica dont la
  pointe de charge sur la semaine reste la plus basse (plus lourdes d'abord) ; `desequilibre` = Σ pointe du plus chargé /
  Σ charge moyenne − 1.
- `repartition.Repartiteur` : battement (présence), chef (verrou), recalcul à la stabilisation des vivants ou au contrôle
  périodique, détection du changement d'affectation par le numéro de génération (le JSON d'affectation n'est relu que s'il a
  changé).
- `RegistreRedis` : `<clé>:repartition:{membre:<i>, chef, affectation, generation, ack:<i>}`. `RegistreMemoire` pour les essais.
- `Donnees.appliquer(Configuration)` : état remplacé d'un bloc (`Etat` : configuration, tables, objets, index) ; un hôte
  inchangé garde son `Surveille` ; la table `status` et ses réglages généraux ne changent pas. Les écouteurs sont prévenus
  après le remplacement, retraits d'abord du dernier inscrit au premier (l'ordonnanceur s'arrête avant que les états ne
  soient écrits), puis ajouts dans l'ordre (états relus avant que l'ordonnanceur ne planifie).
- Transfert en deux temps (`Repartiteur`) : le perdant retire, écrit l'état (`Sauvegarde.retirer`) et acquitte la
  génération ; le gagnant attend les acquittements des réplicas vivants (au plus `transfert`), puis ajoute (`Sauvegarde.ajouter`
  relit l'état, `Suivi.ajouter` relit commentaires, downtimes et acquittements, `Ordonnanceur.ajouter` planifie).
- `Ordonnanceur` : ensemble des objets actifs ; les tâches d'un objet retiré s'éteignent et le résultat d'un contrôle en vol est jeté.
- Données partagées : un seul hash d'états ; `Base.limiterAuxHotes` filtre l'historique et les notifications par hôte au lieu
  de la colonne `replica` ; `Sauvegarde` ne supprime plus les états inconnus et garde les réglages généraux par réplica.

## Choix de ma part (à relire)

- Le rechargement à chaud couvre aussi un changement de configuration (RESTART_PROGRAM : fichiers relus, vérifiés, puis
  `Donnees.appliquer` ; un hôte modifié est retiré puis ajouté, `configurationChangee` prévient escalades et dépendances).
  Un hôte nouveau absent de l'affectation va à `hash(nom) % membres`, pareil pour tous, jusqu'à la réévaluation du chef.
  Les composants à état par objet (notifications annoncées, historique d'oscillation, fraîcheur, zones,
  dépendances, escalades) lisent les objets du moment ou nettoient à la sortie d'un hôte.
- Le battement continue pendant le démarrage d'un pod mais l'affectation n'est appliquée qu'à la fin (`activer`), tout de
  suite et sans attendre le battement suivant : un composant inscrit trop tard rangerait mal un changement.
- Isolement : un réplica dont le registre ne répond plus depuis `isolement` (10 s, inférieur à `presence`) cesse de contrôler,
  car les autres le croient mort et reprennent ses hôtes. Choix : éviter le double contrôle plutôt que garder des contrôles
  pendant une panne de Redis (qui arrête alors toute la supervision). `0s` désactive.
- `transfert` passe à 60 s : il ne joue plus que pour un réplica vivant qui n'acquitte pas.
- Un `_REPLICA` sur un réplica absent n'empêche pas la supervision : l'hôte est repris ailleurs, avec un avertissement. Une
  supervision depuis un autre réseau peut donner de fausses alertes ; ne pas superviser serait pire.
- `guetteur.partage.total` devient le nombre maximal de réplicas (identifiants de commentaires et d'arrêts, bornes de
  `_REPLICA`), pas le nombre courant.
