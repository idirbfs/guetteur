-- V2 : support du moteur d'ordonnancement

-- Etat du dernier déclenchement traité (base du rattrapage)
ALTER TABLE job_trigger ADD COLUMN last_fired_at TIMESTAMP;

-- Date de prochaine tentative (gestion des retries différés)
ALTER TABLE run ADD COLUMN next_attempt_at TIMESTAMP;

-- Une chaîne ne peut avoir qu'une production par date de production
ALTER TABLE production ADD CONSTRAINT uq_production_chain_date UNIQUE (chain_id, date_production);

CREATE INDEX idx_run_production ON run (production_id);
CREATE INDEX idx_run_status ON run (status);
CREATE INDEX idx_production_status ON production (status);
