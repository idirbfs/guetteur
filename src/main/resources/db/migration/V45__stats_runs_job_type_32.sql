-- V45 : les cumuls de la page Runs (V37) gardaient job_type en VARCHAR(16), alors que job.type est en VARCHAR(32) depuis
-- V18 : un run ERREUR_APPLICATION (18 caractères) faisait échouer tout le lot de cumul. Élargissement sans réécriture
-- (PostgreSQL : VARCHAR(16) -> VARCHAR(32) ne réécrit ni la table ni la clé primaire).
ALTER TABLE run_stat_minute ALTER COLUMN job_type SET DATA TYPE VARCHAR(32);
ALTER TABLE run_stat_heure ALTER COLUMN job_type SET DATA TYPE VARCHAR(32);
ALTER TABLE run_stat_jour ALTER COLUMN job_type SET DATA TYPE VARCHAR(32);
