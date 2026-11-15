-- V23 : droits par environnement (portée ENV:<code>) et par application (portée APP:<id de la chaîne>).
-- Additif : les droits existants (GLOBAL, ancien regroupement) ne changent pas. Les lignes de droit d'environnement et
-- d'application sont créées par CatalogueDroits (au démarrage et à la création des environnements et des applications) ;
-- elles partent par cascade avec l'environnement ou la chaîne. Aucune donnée n'est réécrite ici (migration instantanée).
ALTER TABLE droit ADD COLUMN environment_id BIGINT REFERENCES environment (id) ON DELETE CASCADE;
ALTER TABLE droit ADD COLUMN chain_id BIGINT REFERENCES chain (id) ON DELETE CASCADE;
CREATE INDEX idx_droit_environment ON droit (environment_id);
CREATE INDEX idx_droit_chain ON droit (chain_id);

-- Temps réel : code de l'environnement de la chaîne, pour filtrer les événements selon les droits d'environnement.
ALTER TABLE realtime_event ADD COLUMN environment_code VARCHAR(64);
