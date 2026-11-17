-- Instance unique d'agent : instance détentrice de la session et dernier refus d'une connexion concurrente.
ALTER TABLE agent ADD COLUMN session_instance VARCHAR(36);
ALTER TABLE agent ADD COLUMN connexion_refusee_le TIMESTAMP;
ALTER TABLE agent ADD COLUMN connexion_refusee_hote VARCHAR(255);
