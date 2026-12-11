-- Plusieurs Guetteur peuvent partager la base (guetteur.partage) : chaque ligne appartient au réplica qui l'a écrite.
-- Les lignes existantes appartiennent au réplica 0.
alter table evenement add column replica int not null default 0;
alter table notification add column replica int not null default 0;
