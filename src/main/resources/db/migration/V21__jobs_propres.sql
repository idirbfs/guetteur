-- V21 : propriété des jobs (un job appartient à UNE chaîne) et variables d'ancienne application copiées.
--
-- job.chain_id : chaîne propriétaire. Pour un job utilisé par k chaînes (chain_step.job_id, étapes retirées
-- incluses) : le job d'origine reste à la chaîne de plus petit id, et k-1 exemplaires (copie de tous les champs)
-- sont créés pour les autres, dont les étapes sont réaffectées. job.copie_de garde l'origine d'une copie.
-- Les runs ne sont JAMAIS modifiés : run.job_id continue de désigner le job d'origine (qui reste en base).
-- Jobs jamais utilisés par une étape : conservés tels quels avec chain_id NULL (rien n'est supprimé ; les runs
-- et les déclencheurs JOB peuvent les référencer), listés dans une entrée d'audit MIGRATION_JOBS_ORPHELINS.
-- Déclencheurs de type JOB : conservés sans changement (le moteur n'en tire déjà aucune production).
ALTER TABLE job ADD COLUMN chain_id BIGINT REFERENCES chain (id);
ALTER TABLE job ADD COLUMN copie_de BIGINT REFERENCES job (id);

-- Index d'abord : sans eux, chaque sous-requête corrélée ci-dessous parcourait toute la table (des dizaines de milliers de jobs
-- × des centaines de milliers d'étapes) et la migration dépassait la sonde de vivacité du pod au démarrage (boucle de
-- redémarrage). Mesuré par MigrationHierarchieVolumePostgresTest.
CREATE INDEX idx_chain_step_job ON chain_step (job_id);
CREATE INDEX idx_job_chain ON job (chain_id);
CREATE INDEX idx_job_copie_de ON job (copie_de, chain_id);

UPDATE job SET chain_id = (SELECT MIN(s.chain_id) FROM chain_step s WHERE s.job_id = job.id);

INSERT INTO job (application_id, name, description, type, task_payload, timeout_seconds, retry_count,
                 retry_delay_seconds, enabled, agent_id, chain_id, copie_de)
SELECT j.application_id, j.name, j.description, j.type, j.task_payload, j.timeout_seconds, j.retry_count,
       j.retry_delay_seconds, j.enabled, j.agent_id, p.chain_id, j.id
FROM job j
JOIN (SELECT DISTINCT job_id, chain_id FROM chain_step) p ON p.job_id = j.id
WHERE j.copie_de IS NULL AND j.chain_id IS NOT NULL AND p.chain_id <> j.chain_id;

UPDATE chain_step SET job_id = (SELECT j.id FROM job j WHERE j.copie_de = chain_step.job_id AND j.chain_id = chain_step.chain_id)
WHERE EXISTS (SELECT 1 FROM job j WHERE j.copie_de = chain_step.job_id AND j.chain_id = chain_step.chain_id);

-- Nom unique par chaîne : deux jobs distincts de même nom (insensible à la casse) dans une même chaîne
-- (possible : les étapes pouvaient pointer des jobs d'autres applications). Le plus grand id reçoit
-- « (<nom de la chaîne>) », puis « #<id> » en dernier recours.
UPDATE job SET name = SUBSTRING(name, 1, 60) || ' (' || SUBSTRING((SELECT c.name FROM chain c WHERE c.id = job.chain_id), 1, 60) || ')'
WHERE chain_id IS NOT NULL
  AND EXISTS (SELECT 1 FROM job j2 WHERE j2.chain_id = job.chain_id AND LOWER(j2.name) = LOWER(job.name) AND j2.id < job.id);
UPDATE job SET name = SUBSTRING(name, 1, 100) || ' #' || CAST(id AS VARCHAR(20))
WHERE chain_id IS NOT NULL
  AND EXISTS (SELECT 1 FROM job j2 WHERE j2.chain_id = job.chain_id AND LOWER(j2.name) = LOWER(job.name) AND j2.id < job.id);

CREATE UNIQUE INDEX uq_job_chain_name ON job (chain_id, name);

-- Variables de l'ancienne application : copiées en portée CHAIN dans chaque chaîne issue de cette application,
-- sauf si la chaîne définit déjà ce nom (la chaîne l'emportait déjà). Les variables APPLICATION restent en place
-- (lecture héritée : priorité chaîne > application inchangée, donc aucune résolution ne change). Les valeurs
-- (secrets compris) sont copiées telles quelles et ne figurent jamais dans l'audit. chain.version n'est pas
-- incrémentée : ce n'est pas une publication.
INSERT INTO variable (scope, scope_id, name, var_value, secret)
SELECT 'CHAIN', c.id, v.name, v.var_value, v.secret
FROM variable v
JOIN chain c ON c.application_id = v.scope_id
WHERE v.scope = 'APPLICATION'
  AND NOT EXISTS (SELECT 1 FROM variable x WHERE x.scope = 'CHAIN' AND x.scope_id = c.id AND x.name = v.name);

-- Audit (identifiants et nombres seulement) ; absent sur une base vide.
INSERT INTO audit_log (ts, action, target, who, details)
SELECT CURRENT_TIMESTAMP, 'MIGRATION_JOBS_PROPRES', 'environment _OLD_', 'migration V21',
       CAST((SELECT COUNT(*) FROM job WHERE copie_de IS NOT NULL) AS VARCHAR(20))
       || ' exemplaire(s) de job créé(s) pour les jobs partagés entre chaînes'
WHERE EXISTS (SELECT 1 FROM job WHERE copie_de IS NOT NULL);

INSERT INTO audit_log (ts, action, target, who, details)
SELECT CURRENT_TIMESTAMP, 'MIGRATION_JOBS_ORPHELINS', 'environment _OLD_', 'migration V21',
       CAST(COUNT(*) AS VARCHAR(20)) || ' job(s) sans étape conservés sans propriétaire (chain_id NULL), ids : '
       || STRING_AGG(CAST(id AS VARCHAR(20)), ',' ORDER BY id)
FROM job WHERE chain_id IS NULL
HAVING COUNT(*) > 0;
