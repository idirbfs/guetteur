# Lot 2A : bugs et limites connues

## Front (`APP0000-UI`, branche `fix/lot2-bugs`)
- **Sélecteur de job (`job-combo`)** : non reproduit en l'état sur une nouvelle étape (la liste propose bien les jobs de
  `GET /jobs?page=0&size=30`). Cause plausible corrigée : une page vide (jobs écartés par le filtre de droits du
  `JobController`, dont `total` reste élevé) arrêtait la lecture (`fini = !items.length`). La lecture se poursuit
  désormais jusqu'au total. Test : page 0 vide avec `total = 40`, la page 1 est lue.
- **« Supprimer l'étape »** : le bouton ouvrait une confirmation placée sous un panneau très long (hors de l'écran,
  donc « sans effet »). La suppression est désormais immédiate ; elle est annulable (Annuler / Ctrl+Z) comme la
  touche Suppr.
- **Temps réel** : sur indice de conception avec version inchangée, l'éditeur relit les jobs des étapes
  (`jobsParIds`) sans toucher au brouillon.

## Back
- **Événement `CHAIN_UPDATED` sur modification de job** : `JobController.update` publie, après commit, un événement
  par chaîne ayant une étape non retirée sur le job (`ChainStepRepository.findChainIdsUsingJob`). Pas de bump de
  `chain.version` (elle ne suit que la conception de la chaîne ; les jobs sont des objets partagés).
- **Recherche globale** : migration Java `V24__index_recherche_trigramme` (Flyway). Sur PostgreSQL : extension
  `pg_trgm` puis index GIN sur `translate(lower(nom), accents, sans accents)` pour `job`, `connexion`, `calendar`,
  `variable` (expression identique à `RechercheService.sql`), et sur `lower(name)` / `lower(coalesce(description,''))`
  des jobs (`JobRepository.rechercher`). Sur H2 : sans effet. Extension indisponible ou droit refusé : message, pas
  d'échec (recherche sans index). La barrière `offset 0` de `RechercheService.volumineux` est retirée : le motif est
  dans le `WHERE` de la table pour que le planificateur puisse utiliser l'index.
- Exploitation : `CREATE INDEX` (non concurrent) verrouille les écritures sur ces tables le temps de la construction.
