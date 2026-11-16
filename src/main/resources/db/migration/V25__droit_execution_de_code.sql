-- V25 : droit « JOB:EXECUTE_CODE » (écrire du code exécutable : jobs SHELL, SSH, SQL_SCRIPT, AGENT, K8S_JOB), exigé EN PLUS de
-- JOB:WRITE. Additif et instantané. Les lignes de droit sont créées ici pour l'ancien regroupement et les chaînes (portée
-- APP:<id>) ; celles des environnements (portée ENV:<code>, au code validé par CodeDroit : pas d'expression régulière portable
-- H2/PostgreSQL) sont créées par CatalogueDroits au démarrage, qui les donne aussi aux profils « TOUT », comme pour les portées futures.
-- Seuls les profils à inclusion « TOUT » (ADMIN) reçoivent le droit : tout autre profil, y compris ceux qui
-- ont JOB:WRITE, doit se le voir attribuer explicitement dans Administration.
INSERT INTO droit (application_id, portee, type, action)
SELECT a.id, a.code, 'JOB', 'EXECUTE_CODE' FROM application a
WHERE NOT EXISTS (SELECT 1 FROM droit d WHERE d.portee = a.code AND d.type = 'JOB' AND d.action = 'EXECUTE_CODE');

INSERT INTO droit (chain_id, portee, type, action)
SELECT c.id, 'APP:' || CAST(c.id AS VARCHAR(20)), 'JOB', 'EXECUTE_CODE' FROM chain c
WHERE NOT EXISTS (SELECT 1 FROM droit d WHERE d.portee = 'APP:' || CAST(c.id AS VARCHAR(20))
                  AND d.type = 'JOB' AND d.action = 'EXECUTE_CODE');

INSERT INTO profil_droit (profil_id, droit_id)
SELECT p.id, d.id FROM profil p, droit d
WHERE p.inclusion_auto = 'TOUT' AND d.type = 'JOB' AND d.action = 'EXECUTE_CODE'
  AND NOT EXISTS (SELECT 1 FROM profil_droit pd WHERE pd.profil_id = p.id AND pd.droit_id = d.id);

UPDATE securite_version SET version = version + 1 WHERE id = 1;
