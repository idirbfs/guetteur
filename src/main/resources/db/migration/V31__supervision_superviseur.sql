-- Supervision : mise à jour du superviseur par l'agent (cible, état) et capacités déclarées.
ALTER TABLE agent ADD COLUMN superviseur_version_cible VARCHAR(32);
ALTER TABLE agent ADD COLUMN superviseur_maj_etat VARCHAR(16) NOT NULL DEFAULT 'AUCUNE';
ALTER TABLE agent ADD COLUMN superviseur_maj_message VARCHAR(512);
ALTER TABLE agent ADD COLUMN superviseur_maj_ordre_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent ADD COLUMN superviseur_maj_modifie_le TIMESTAMP;
ALTER TABLE agent ADD COLUMN capacites VARCHAR(255);
