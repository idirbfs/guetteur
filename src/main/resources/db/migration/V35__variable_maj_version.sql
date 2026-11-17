-- V35 : compteur de modifications d'une variable (incrémenté à chaque UPDATE par l'entité).
-- Sert d'empreinte pour valider un LANCER préparé à l'avance sur une autre réplique : (nombre, somme des id, somme des
-- compteurs) d'une portée change dès qu'une variable est créée, supprimée ou modifiée. Ce n'est pas un verrou optimiste.
ALTER TABLE variable ADD COLUMN maj_version BIGINT NOT NULL DEFAULT 0;
