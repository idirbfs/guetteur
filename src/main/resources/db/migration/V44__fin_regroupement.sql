-- V44 : fin de l'ancien regroupement « application ». Plus aucune table ni colonne ne le référence depuis V39 à V43
-- (droits, audit, temps réel, variables, connexions, calendriers, jobs) : on retire ce qui restait côté chaînes et droits,
-- puis la table elle-même. Spec docs/superpowers/specs/2026-11-19-suppression-regroupement-design.md.
-- Les droits d'ancien regroupement (droit.application_id non nul) ont été convertis et supprimés par V39.
ALTER TABLE chain DROP COLUMN application_id;
ALTER TABLE chain DROP COLUMN groupe;
ALTER TABLE droit DROP COLUMN application_id;
DROP TABLE application;
