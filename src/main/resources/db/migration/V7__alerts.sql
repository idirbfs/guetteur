-- V7 : règles d'alerte par chaîne (échec, dépassement de durée) et marquage du dépassement déjà alerté.
-- webhook_url NULL = repli sur le webhook global (scheduler.notifications.webhook-url).
-- Pas de cascade : la suppression d'une chaîne supprime explicitement sa règle (ChainController.delete).
CREATE TABLE alert_rule (
    chain_id       BIGINT       PRIMARY KEY REFERENCES chain(id),
    on_failure     BOOLEAN      NOT NULL DEFAULT FALSE,
    on_overrun     BOOLEAN      NOT NULL DEFAULT FALSE,
    overrun_factor NUMERIC(4,1) NOT NULL DEFAULT 2.0,
    webhook_url    VARCHAR(500)
);

-- Une alerte de dépassement au plus par run : drapeau posé par UPDATE conditionnel (sûr entre répliques).
ALTER TABLE run ADD COLUMN overrun_alerted BOOLEAN NOT NULL DEFAULT FALSE;

-- Run forcé OK par un opérateur (historique, jamais remis à zéro) : exclu du calcul de la durée prévue.
ALTER TABLE run ADD COLUMN forced BOOLEAN NOT NULL DEFAULT FALSE;

-- La durée prévue (derniers DONE_OK d'un job) est recalculée à chaque tick pour les runs RUNNING :
-- l'index couvre aussi le tri « ended_at desc, id desc limit 10 » (pas de tri de tous les DONE_OK).
CREATE INDEX idx_run_job_status_ended ON run (job_id, status, ended_at, id);
