-- V33 : exécution cyclique réelle. Une chaîne peut avoir plusieurs productions pour une même date de
-- production : une « occurrence » par cycle d'un déclencheur CYCLIC (0 pour la première, ou pour CRON/MANUAL/WEBHOOK).
ALTER TABLE production ADD COLUMN occurrence INT NOT NULL DEFAULT 0;

ALTER TABLE production DROP CONSTRAINT uq_production_chain_date;
-- l'index unique sert aussi à retrouver la dernière occurrence (chain_id, date_production, max(occurrence))
ALTER TABLE production ADD CONSTRAINT uq_production_chain_date_occ UNIQUE (chain_id, date_production, occurrence);
