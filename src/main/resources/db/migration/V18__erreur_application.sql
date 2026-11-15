-- Erreur d'application : un job peut ne pas propager son échec (job non critique), et un job de type
-- ERREUR_APPLICATION met la production en erreur avec un message.
ALTER TABLE job ADD COLUMN propager_erreur BOOLEAN NOT NULL DEFAULT TRUE;
-- « ERREUR_APPLICATION » (18 caractères) ne tient pas dans VARCHAR(16)
ALTER TABLE job ALTER COLUMN type SET DATA TYPE VARCHAR(32);
ALTER TABLE production ADD COLUMN en_erreur BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE production ADD COLUMN message_erreur VARCHAR(500);
