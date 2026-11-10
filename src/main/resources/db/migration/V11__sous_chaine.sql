-- V11 : sous-chaînes (étape SUB_CHAIN qui lance la production d'une autre chaîne et attend sa fin).

-- Run de l'étape parente qui a CRÉÉ cette production (nul : production lancée par un déclencheur, ou adoptée
-- par une étape sous-chaîne sans l'avoir créée). Sert à savoir quelle étape peut reprendre ou arrêter la fille.
-- ON DELETE SET NULL : la suppression d'un run ne doit pas bloquer, la production fille survit à son parent.
ALTER TABLE production ADD COLUMN parent_run_id BIGINT REFERENCES run (id) ON DELETE SET NULL;

-- Verrou global (une seule ligne) pris en FOR UPDATE par toute écriture du graphe des sous-chaînes
-- (publication de conception, job, étape) : deux écritures simultanées qui fermeraient ensemble un cycle
-- sont sérialisées et la seconde voit l'arc de la première.
CREATE TABLE subchain_lock (
    id INT PRIMARY KEY
);
INSERT INTO subchain_lock (id) VALUES (1);
