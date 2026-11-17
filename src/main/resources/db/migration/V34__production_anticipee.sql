-- V34 : création anticipée des productions. Une production créée avant l'instant de son créneau (scheduler.creneaux.anticipation-ms)
-- porte cet instant dans scheduled_at ; tant qu'il est dans le futur, le moteur ne fait avancer aucun de ses runs. Nul pour toute
-- autre production (créée à l'heure, lancement manuel, webhook, sous-chaîne) : comportement inchangé.
ALTER TABLE production ADD COLUMN scheduled_at TIMESTAMP;
