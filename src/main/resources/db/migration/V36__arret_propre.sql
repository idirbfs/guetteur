-- V36 : arrêt propre (vidange) du serveur et des agents (spec docs/superpowers/specs/2026-11-18-arret-propre-design.md).
-- instance_serveur : une ligne par démarrage de JVM (id = identifiant du lease), battement toutes les 5 s ; une instance est
-- vivante si etat <> 'ARRETEE' et battement récent. run.instance_id : instance qui a lancé un run local (SHELL, HTTP…) ;
-- nul pour les runs remis à un agent et pour les runs antérieurs.
CREATE TABLE instance_serveur (
    id             VARCHAR(64)  PRIMARY KEY,
    pod            VARCHAR(128) NOT NULL,
    demarree_le    TIMESTAMP    NOT NULL,
    battement_le   TIMESTAMP    NOT NULL,
    etat           VARCHAR(20)  NOT NULL,
    vidange_depuis TIMESTAMP
);

ALTER TABLE run ADD COLUMN instance_id VARCHAR(64);

-- agent : vidange avant une mise à jour, une désactivation ou une désinstallation ; suspendu_par_vidange dit si la
-- suspension a été posée par la vidange (et doit donc être levée à la fin de la mise à jour)
ALTER TABLE agent ADD COLUMN vidange_depuis TIMESTAMP;
ALTER TABLE agent ADD COLUMN suspendu_par_vidange BOOLEAN DEFAULT FALSE NOT NULL;
