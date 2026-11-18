-- V37 : page Runs (spec docs/superpowers/specs/2026-11-18-page-runs-design.md §4.1).
-- fin_enregistree_le : heure serveur de la transition vers un statut terminal (filigrane des cumuls ; nul tant que le run
-- est actif) ; retard_ms : retard de démarrage mesuré pour le SLA (nul si non mesuré). Index créés par V38 (sans bloquer).
ALTER TABLE run ADD COLUMN fin_enregistree_le TIMESTAMP;
ALTER TABLE run ADD COLUMN retard_ms BIGINT;

-- Cumuls : une ligne par (tranche, dimensions) ; statut = statut final, ou 'DEMARRE' (démarrages selon started_at, minute
-- seulement). Histogrammes en colonnes : dNN durée, rNN retard (tranches dans com.homelab.app.runs.Tranches).
CREATE TABLE run_stat_minute (
    tranche  TIMESTAMP   NOT NULL,
    chain_id BIGINT      NOT NULL,
    job_type VARCHAR(16) NOT NULL,
    statut   VARCHAR(16) NOT NULL,
    nb BIGINT NOT NULL DEFAULT 0,
    nb_relances BIGINT NOT NULL DEFAULT 0,
    somme_duree_ms BIGINT NOT NULL DEFAULT 0,
    max_duree_ms BIGINT NOT NULL DEFAULT 0,
    nb_retard BIGINT NOT NULL DEFAULT 0,
    somme_retard_ms BIGINT NOT NULL DEFAULT 0,
    max_retard_ms BIGINT NOT NULL DEFAULT 0,
    d01 BIGINT NOT NULL DEFAULT 0,
    d02 BIGINT NOT NULL DEFAULT 0,
    d03 BIGINT NOT NULL DEFAULT 0,
    d04 BIGINT NOT NULL DEFAULT 0,
    d05 BIGINT NOT NULL DEFAULT 0,
    d06 BIGINT NOT NULL DEFAULT 0,
    d07 BIGINT NOT NULL DEFAULT 0,
    d08 BIGINT NOT NULL DEFAULT 0,
    d09 BIGINT NOT NULL DEFAULT 0,
    d10 BIGINT NOT NULL DEFAULT 0,
    d11 BIGINT NOT NULL DEFAULT 0,
    d12 BIGINT NOT NULL DEFAULT 0,
    r01 BIGINT NOT NULL DEFAULT 0,
    r02 BIGINT NOT NULL DEFAULT 0,
    r03 BIGINT NOT NULL DEFAULT 0,
    r04 BIGINT NOT NULL DEFAULT 0,
    r05 BIGINT NOT NULL DEFAULT 0,
    r06 BIGINT NOT NULL DEFAULT 0,
    r07 BIGINT NOT NULL DEFAULT 0,
    r08 BIGINT NOT NULL DEFAULT 0,
    r09 BIGINT NOT NULL DEFAULT 0,
    r10 BIGINT NOT NULL DEFAULT 0,
    r11 BIGINT NOT NULL DEFAULT 0,
    r12 BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (tranche, chain_id, job_type, statut)
);

CREATE TABLE run_stat_heure (
    tranche     TIMESTAMP   NOT NULL,
    chain_id    BIGINT      NOT NULL,
    job_id      BIGINT      NOT NULL,
    job_type    VARCHAR(16) NOT NULL,
    agent_id    BIGINT      NOT NULL,
    instance_id VARCHAR(64) NOT NULL,
    statut      VARCHAR(16) NOT NULL,
    nb BIGINT NOT NULL DEFAULT 0,
    nb_relances BIGINT NOT NULL DEFAULT 0,
    somme_duree_ms BIGINT NOT NULL DEFAULT 0,
    max_duree_ms BIGINT NOT NULL DEFAULT 0,
    nb_retard BIGINT NOT NULL DEFAULT 0,
    somme_retard_ms BIGINT NOT NULL DEFAULT 0,
    max_retard_ms BIGINT NOT NULL DEFAULT 0,
    d01 BIGINT NOT NULL DEFAULT 0,
    d02 BIGINT NOT NULL DEFAULT 0,
    d03 BIGINT NOT NULL DEFAULT 0,
    d04 BIGINT NOT NULL DEFAULT 0,
    d05 BIGINT NOT NULL DEFAULT 0,
    d06 BIGINT NOT NULL DEFAULT 0,
    d07 BIGINT NOT NULL DEFAULT 0,
    d08 BIGINT NOT NULL DEFAULT 0,
    d09 BIGINT NOT NULL DEFAULT 0,
    d10 BIGINT NOT NULL DEFAULT 0,
    d11 BIGINT NOT NULL DEFAULT 0,
    d12 BIGINT NOT NULL DEFAULT 0,
    r01 BIGINT NOT NULL DEFAULT 0,
    r02 BIGINT NOT NULL DEFAULT 0,
    r03 BIGINT NOT NULL DEFAULT 0,
    r04 BIGINT NOT NULL DEFAULT 0,
    r05 BIGINT NOT NULL DEFAULT 0,
    r06 BIGINT NOT NULL DEFAULT 0,
    r07 BIGINT NOT NULL DEFAULT 0,
    r08 BIGINT NOT NULL DEFAULT 0,
    r09 BIGINT NOT NULL DEFAULT 0,
    r10 BIGINT NOT NULL DEFAULT 0,
    r11 BIGINT NOT NULL DEFAULT 0,
    r12 BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (tranche, chain_id, job_id, agent_id, instance_id, statut)
);

CREATE TABLE run_stat_jour (
    tranche     TIMESTAMP   NOT NULL,
    chain_id    BIGINT      NOT NULL,
    job_id      BIGINT      NOT NULL,
    job_type    VARCHAR(16) NOT NULL,
    agent_id    BIGINT      NOT NULL,
    instance_id VARCHAR(64) NOT NULL,
    statut      VARCHAR(16) NOT NULL,
    nb BIGINT NOT NULL DEFAULT 0,
    nb_relances BIGINT NOT NULL DEFAULT 0,
    somme_duree_ms BIGINT NOT NULL DEFAULT 0,
    max_duree_ms BIGINT NOT NULL DEFAULT 0,
    nb_retard BIGINT NOT NULL DEFAULT 0,
    somme_retard_ms BIGINT NOT NULL DEFAULT 0,
    max_retard_ms BIGINT NOT NULL DEFAULT 0,
    d01 BIGINT NOT NULL DEFAULT 0,
    d02 BIGINT NOT NULL DEFAULT 0,
    d03 BIGINT NOT NULL DEFAULT 0,
    d04 BIGINT NOT NULL DEFAULT 0,
    d05 BIGINT NOT NULL DEFAULT 0,
    d06 BIGINT NOT NULL DEFAULT 0,
    d07 BIGINT NOT NULL DEFAULT 0,
    d08 BIGINT NOT NULL DEFAULT 0,
    d09 BIGINT NOT NULL DEFAULT 0,
    d10 BIGINT NOT NULL DEFAULT 0,
    d11 BIGINT NOT NULL DEFAULT 0,
    d12 BIGINT NOT NULL DEFAULT 0,
    r01 BIGINT NOT NULL DEFAULT 0,
    r02 BIGINT NOT NULL DEFAULT 0,
    r03 BIGINT NOT NULL DEFAULT 0,
    r04 BIGINT NOT NULL DEFAULT 0,
    r05 BIGINT NOT NULL DEFAULT 0,
    r06 BIGINT NOT NULL DEFAULT 0,
    r07 BIGINT NOT NULL DEFAULT 0,
    r08 BIGINT NOT NULL DEFAULT 0,
    r09 BIGINT NOT NULL DEFAULT 0,
    r10 BIGINT NOT NULL DEFAULT 0,
    r11 BIGINT NOT NULL DEFAULT 0,
    r12 BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (tranche, chain_id, job_id, agent_id, instance_id, statut)
);

CREATE INDEX idx_run_stat_minute_tranche ON run_stat_minute (tranche);
CREATE INDEX idx_run_stat_heure_tranche ON run_stat_heure (tranche);
CREATE INDEX idx_run_stat_jour_tranche ON run_stat_jour (tranche);

-- filigranes des cumuls ('fins' : fin_enregistree_le ; 'demarres' : started_at ; 'historique' : rattrapage selon ended_at)
-- dernier_id : id du dernier run lu à cet horodatage (pagination par clé composée (valeur, dernier_id) : des runs à
-- horodatage égal en bord de lot ne sont ni perdus ni comptés deux fois) ; pour 'historique', progression par id.
CREATE TABLE run_stat_filigrane (
    mesure     VARCHAR(16) PRIMARY KEY,
    valeur     TIMESTAMP   NOT NULL,
    dernier_id BIGINT      NOT NULL DEFAULT 0
);
