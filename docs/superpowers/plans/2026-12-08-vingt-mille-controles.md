# 20 000 contrôles sur une machine

Demande : créer 20 000 supervisions et les exécuter sur WSL, en autonomie, sans attendre les fichiers réels.
Couvre une tranche mince des plans 2 à 5 de la conception.

1. Lecture des `.cfg` (`command`, `host`, `service`, `use`, `$USERn$`), refus de tout le reste.
2. Générateur : un dossier par application avec `hosts.cfg` et `services.cfg`, cibles en boucle locale uniquement.
3. Exécution des plugins sans shell, ordonnancement étalé, états SOFT et HARD, visibles dans Thruk.
4. Mesure sur WSL.

Raccourcis assumés : ordonnanceur et exécution dans la même JVM, états en mémoire (perdus au redémarrage). Redis,
workers distants et notifications restent à faire.
