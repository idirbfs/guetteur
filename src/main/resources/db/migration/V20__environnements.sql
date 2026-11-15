-- V20 : environnements (phase P1 de la hiérarchie environnements > applications > jobs).
-- Vocabulaire : le code appelle encore « chaîne » ce que l'interface appellera « application » ; l'ancien
-- regroupement `application` est conservé en lecture seule (droits, connexions, calendriers) le temps de la
-- transition et devient l'étiquette `chain.groupe`.
--
-- Cette migration est transactionnelle (Flyway) et ne supprime ni ne réécrit aucune donnée métier, sauf les
-- noms de chaînes en doublon dans un même environnement (suffixés, voir plus bas).

-- 1. Environnement _OLD_ : reçoit toutes les chaînes existantes.
INSERT INTO environment (code, description)
SELECT '_OLD_', 'Applications migrées depuis l''ancien regroupement'
WHERE NOT EXISTS (SELECT 1 FROM environment WHERE code = '_OLD_');

-- 2. Chaîne : environnement, étiquette (ancien code d'application) et position dans le graphe de l'environnement.
ALTER TABLE chain ADD COLUMN environment_id BIGINT REFERENCES environment (id);
ALTER TABLE chain ADD COLUMN groupe VARCHAR(64);
ALTER TABLE chain ADD COLUMN env_x DOUBLE PRECISION;
ALTER TABLE chain ADD COLUMN env_y DOUBLE PRECISION;
-- Même contrainte que les positions d'étapes (V10) : les deux ensemble, bornées, ni NaN ni infini.
ALTER TABLE chain ADD CONSTRAINT ck_chain_env_position CHECK (
    (env_x IS NULL AND env_y IS NULL)
    OR (env_x IS NOT NULL AND env_y IS NOT NULL
        AND env_x BETWEEN -100000 AND 100000 AND env_y BETWEEN -100000 AND 100000));

UPDATE chain SET environment_id = (SELECT e.id FROM environment e WHERE e.code = '_OLD_'),
                 groupe = (SELECT a.code FROM application a WHERE a.id = chain.application_id);

-- 3. Unicité du nom par environnement. Aucun index d'unicité n'existait sur chain.name (V1, ni ailleurs) : deux anciennes
-- applications pouvaient donc avoir une chaîne de même nom, ce qui devient un doublon dans _OLD_. La chaîne
-- de plus grand id reçoit le suffixe « (<groupe>) » ; un éventuel doublon résiduel reçoit « #<id> ».
UPDATE chain SET name = SUBSTRING(name, 1, 60) || ' (' || groupe || ')'
WHERE EXISTS (SELECT 1 FROM chain c2 WHERE c2.environment_id = chain.environment_id
                                       AND c2.name = chain.name AND c2.id < chain.id);
UPDATE chain SET name = SUBSTRING(name, 1, 100) || ' #' || CAST(id AS VARCHAR(20))
WHERE EXISTS (SELECT 1 FROM chain c2 WHERE c2.environment_id = chain.environment_id
                                       AND c2.name = chain.name AND c2.id < chain.id);

ALTER TABLE chain ALTER COLUMN environment_id SET NOT NULL;
-- Index NON unique à dessein : l'unicité (409) est appliquée par ChainController. Un index unique ferait échouer
-- tout appelant qui crée directement des chaînes de même nom dans _OLD_ (tests partageant une base, écrans
-- hérités) ; il pourra être durci quand l'ancien regroupement disparaîtra.
CREATE INDEX idx_chain_environment_name ON chain (environment_id, name);

-- 4. Calendriers et connexions : rattachés à l'environnement (rempli = _OLD_). Colonne laissée NULLABLE : les
-- écrans hérités rattachent encore à l'ancienne application (colonne application_id conservée) et fixent _OLD_ ;
-- le NOT NULL viendra avec la suppression de l'ancien regroupement.
ALTER TABLE calendar ADD COLUMN environment_id BIGINT REFERENCES environment (id);
ALTER TABLE connexion ADD COLUMN environment_id BIGINT REFERENCES environment (id);
UPDATE calendar SET environment_id = (SELECT e.id FROM environment e WHERE e.code = '_OLD_');
UPDATE connexion SET environment_id = (SELECT e.id FROM environment e WHERE e.code = '_OLD_');

-- 5. Trace d'audit (aucune valeur sensible) ; absente sur une base vide.
INSERT INTO audit_log (ts, action, target, who, details)
SELECT CURRENT_TIMESTAMP, 'MIGRATION_ENVIRONNEMENTS', 'environment _OLD_', 'migration V20',
       CAST((SELECT COUNT(*) FROM chain) AS VARCHAR(20)) || ' chaîne(s), '
       || CAST((SELECT COUNT(*) FROM calendar) AS VARCHAR(20)) || ' calendrier(s) et '
       || CAST((SELECT COUNT(*) FROM connexion) AS VARCHAR(20)) || ' connexion(s) rattachés à _OLD_'
WHERE EXISTS (SELECT 1 FROM chain);
