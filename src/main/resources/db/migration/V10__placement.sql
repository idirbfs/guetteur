-- V10 : placement libre des boîtes de l'éditeur graphique.
-- pos_x / pos_y : position de l'étape dans le graphe de conception. NULL = pas de position (le front
-- place automatiquement). Les deux colonnes vont ensemble et restent dans [-100000 ; 100000] ; la
-- contrainte rejette aussi NaN et l'infini (le prédicat BETWEEN est faux pour eux). Les IS NOT NULL sont
-- nécessaires : un CHECK dont le résultat est inconnu (NULL) est accepté, ce qui laisserait passer une
-- demi-position. Une étape retirée garde sa position (non renvoyée à la lecture).
ALTER TABLE chain_step ADD COLUMN pos_x DOUBLE PRECISION;
ALTER TABLE chain_step ADD COLUMN pos_y DOUBLE PRECISION;
ALTER TABLE chain_step ADD CONSTRAINT ck_chain_step_position CHECK (
    (pos_x IS NULL AND pos_y IS NULL)
    OR (pos_x IS NOT NULL AND pos_y IS NOT NULL
        AND pos_x BETWEEN -100000 AND 100000 AND pos_y BETWEEN -100000 AND 100000));
